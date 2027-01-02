;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.persistence
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-merge :as mch]
   [app.common.files.revision-commits :as rc]
   [app.common.files.tokens :as cfo]
   [app.common.logging :as log]
   [app.common.thumbnails :as thc]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.common :as-alias dc]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.persistence.order :as porder]
   [app.main.data.persistence.replay :as replay]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.path.state :as path.state]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.undo :as dwu]
   [app.main.errors :as errors]
   [app.main.features :as features]
   [app.main.features.pointer-map :as fpmap]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.util.i18n :refer [tr]]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(declare ^:private run-persistence-task)
(declare ^:private persist-commit)
(declare ^:private resume-persistence)
(declare ^:private slow-retry-cycle)
(declare ^:private flush-buffer)
(declare ^:private commit-persisted)
(declare ^:private discard-commit)
(declare ^:private settle-opt-in)
(declare ^:private reconcile-file)
(declare ^:private prune-removed-shapes)
(declare rejected-tag)
(declare repaired-rejected-tag)
(declare ^:private notify-file-repairs)
(declare ^:private settle-replaced-head)
(declare ^:private classify-save-failure)
(declare request-catch-up)
(declare forget-other-versions)

(log/set-level! :warn)

(def revn-data (atom {}))
(defonce ^:private active-requests (atom #{}))
(def queue-conj (fnil conj #queue []))

(def force-persist? #(= % ::force-persist))

(def slow-retry-delay-ms
  "Pause between the attempts of a queue whose backoff is spent: one attempt
  per cycle, until it saves or the retry window closes."
  30000)

(def retry-give-up-ms
  "How long a queue that keeps failing on transport errors is sent again."
  (* 24 60 60 1000))

(def slow-failure-ms
  "An attempt that fails after this long may have kept the backend busy,
  as a gateway timeout does, so it counts towards `max-slow-failures`."
  (* 90 1000))

(def max-slow-failures
  "Slow failures a queued commit may collect before the slow cycle stops
  sending it. Fast failures, such as being offline, never count."
  3)

;; Wait for the changes stored before a saved commit, then reload the file.
(def ^:private unseen-changes-timeout-ms 10000)

(def ^:private kept-rejected-tag :persistence-rejected-kept)

(def ^:private saving-stall-timeout-ms (* 5 60 1000))
(def ^:private saving-check-interval-ms 30000)
(def ^:private save-wait-timeout-ms (* 2 60 1000))
;; Longer than the stall threshold so a hung save is reported before it is retried.
(def ^:private save-request-timeout-ms (* 7 60 1000))

(defn terminal-status?
  "True when a persistence snapshot releases waiters: a failed save, or
  a settled (`nil` / `:saved`) empty queue and buffer. Anything else —
  `:pending`, `:saving`, the `:retrying` episode, or commits still in the
  buffer (the status turns `:saved` as soon as the queue empties) — keeps
  waiting."
  [{:keys [status queue buffer reconciliations]}]
  (boolean
   (or (= status :error)
       (and (empty? reconciliations)
            (empty? queue)
            (empty? buffer)
            (or (nil? status) (= status :saved))))))

(defn wait-persisted-or-error
  "Returns an observable that emits the first terminal persistence status
   (nil | :saved) and completes. Raises when the queue has failed and, with
   a timeout-ms, when persistence does not settle in time."
  ([] (wait-persisted-or-error save-wait-timeout-ms))
  ([timeout-ms]
   (let [base (->> (rx/from-atom refs/persistence {:emit-current-value? true})
                   (rx/filter terminal-status?)
                   (rx/take 1)
                   (rx/mapcat (fn [{:keys [status error]}]
                                (if (= status :error)
                                  (rx/throw (ex-info "Changes could not be saved"
                                                     (merge {:type :persistence :code :save-failed} error)))
                                  (rx/of status)))))]
     (cond->> base
       timeout-ms
       (rx/timeout timeout-ms
                   (rx/throw (ex-info "Timed out waiting for changes to be saved"
                                      {:type :persistence :code :save-timeout})))))))

(defn wait-persisted
  "Best-effort variant of `wait-persisted-or-error`: a failed or timed out
   save completes the observable silently instead of raising."
  ([] (wait-persisted nil))
  ([timeout-ms]
   (->> (wait-persisted-or-error timeout-ms)
        (rx/catch (fn [_] (rx/empty))))))

(defn force-persist-and-wait
  "Convenience that emits the force-persist event and then waits for
   persistence to settle. Returns the combined observable."
  ([] (force-persist-and-wait nil))
  ([timeout-ms]
   (rx/concat (rx/of ::force-persist) (wait-persisted timeout-ms))))

(defn- files-queued?
  "True when the queue in `pstate` still holds changes of any of `file-ids`."
  [{:keys [queue index reconciliations]} file-ids]
  (boolean (or (some file-ids (keys reconciliations))
               (some #(contains? file-ids (get-in index [% :file-id])) queue))))

(defn unsaved-changes?
  "True when any of `file-ids` has changes the server does not have yet."
  [state file-ids]
  (files-queued? (:persistence state) file-ids))

(defn force-persist-files-and-wait
  "Sends the pending changes and waits until no change of `file-ids` is
  queued, saving fails, or `timeout-ms` passes. Never raises; check
  `unsaved-changes?` afterwards."
  [file-ids timeout-ms]
  (rx/concat
   (rx/of ::force-persist)
   (->> (rx/from-atom refs/persistence {:emit-current-value? true})
        (rx/filter #(or (= :error (:status %))
                        (not (files-queued? % file-ids))))
        (rx/take 1)
        (rx/ignore)
        (rx/timeout timeout-ms (rx/empty)))))

(defn- next-status
  "Refuses downgrades: a save in progress stays :saving, a failed save
  stays :error until persistence is resumed, and a retrying episode stays
  :retrying until it saves or errors (re-entries send under the episode
  instead of resetting it)."
  [from to]
  (cond
    (and (= to :pending) (= from :saving))         from
    (and (= from :error) (#{:pending :saving} to)) from
    (and (= from :retrying) (#{:pending :saving} to)) from
    :else                                          to))

(defn- count-unsaved-commits
  "Local commits not saved yet, queued or buffered, of every file."
  [state]
  (let [{:keys [queue index buffer]} (:persistence state)]
    (+ (count (mapcat #(get-in index [% :commits]) queue))
       (count buffer))))

(defn- nothing-to-save?
  [{:keys [buffer queue]}]
  (and (empty? buffer) (empty? queue)))

(defn- settle-empty-pending
  [pstate]
  (cond-> pstate
    (and (= :pending (:status pstate))
         (empty? (:reconciliations pstate))
         (nothing-to-save? pstate))
    (assoc :status :saved)))

(defn- update-status
  "Moves persistence to `status`. A delayed :pending notice is ignored
  when nothing is left to save (e.g. a rollback already dropped the edit)."
  [status]
  (ptk/reify ::update-status
    ptk/UpdateEvent
    (update [_ state]
      (update state :persistence
              (fn [pstate]
                (log/trc :hint "update-status"
                         :from (:status pstate)
                         :to status)
                (let [status (if (and (= :pending status) (nothing-to-save? pstate))
                               (:status pstate)
                               (next-status (:status pstate) status))]
                  (cond-> (assoc pstate :status status)
                    (#{:pending :saving} status)
                    (update :last-progress-at d/nilv (inst-ms (ct/now)))

                    (#{:error :saved} status)
                    (dissoc :run-id :last-progress-at :stall-reported))))))))

(def ^:private busy-server-codes
  "Database timeout codes shown as a busy server."
  #{:statement-timeout :idle-in-transaction-timeout})

(defn- busy-server-error?
  "True when a failure should show the busy-server retry notice. A
  timeout alone says nothing about whether the save committed."
  [{:keys [type cause-type code]}]
  (let [type (or cause-type type)]
    (or (= :rate-limit type)
        (and (= :server-error type)
             (contains? busy-server-codes code)))))

(defn transient-error?
  "True when a save failure is worth retrying with backoff: a transient
  transport failure (from the shared `repo/retryable-types` set, which says
  nothing about the edits themselves), a busy backend, or an unusable save
  response. Everything else (auth, validation, state) is terminal and keeps
  the `:error` path. Checked against both `:type` and `:cause-type` because
  `persistence-failed` wraps the original cause under `:type :persistence`."
  [{:keys [type cause-type code] :as error}]
  (boolean
   (or (contains? rp/retryable-types type)
       (contains? rp/retryable-types cause-type)
       (busy-server-error? error)
       (= :invalid-save-response code))))

(def ^:private retry-delays-ms
  "Backoff delays (ms) between save retries; the count is the retry budget.
  A plain value (not a dynamic var): dynamic bindings do not survive `await`
  continuations, so tests instant-trigger retries by stubbing `rx/timer`."
  [2000 8000 20000])

(def ^:private reconnecting-tag
  "Tag of the single reconnect notice: re-showing replaces it by
  construction (the store holds one toast), and it is hidden by tag on
  save or on terminal failure."
  :persistence-reconnecting)

(defn- retry-window-open?
  "True while a failing queue may still be sent again."
  [pstate]
  (let [since (:failing-since pstate)]
    (or (nil? since)
        (< (- (inst-ms (ct/now)) since) retry-give-up-ms))))

(defn- slow-retry-pending?
  "True when the queue is halted by a transport failure that the slow retry
  cycle keeps sending. A commit whose attempts keep failing slowly is not
  sent again: each attempt may cost the backend the whole save."
  [{:keys [status error slow-failures] :as pstate}]
  (and (= :error status)
       (transient-error? error)
       (retry-window-open? pstate)
       (< (or slow-failures 0) max-slow-failures)))

(defn save-retrying?
  "True while the slow cycle keeps resending a failed queue, including
  while one of its attempts is in flight."
  [pstate]
  (or (true? (:recovering pstate))
      (slow-retry-pending? pstate)))

(defn- report-stalled-persistence
  [now]
  (ptk/reify ::report-stalled-persistence
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:persistence :stall-reported] true))

    ptk/EffectEvent
    (effect [_ state _]
      (let [{:keys [queue index status run-id last-progress-at]} (:persistence state)
            commit-id (peek queue)
            commit    (get index commit-id)
            hint      "File saving has made no progress for more than five minutes"
            cause     (ex/error :type :persistence
                                :hint hint
                                :code :saving-stalled
                                :file-id (or (:file-id commit) (:current-file-id state))
                                :commit-id commit-id
                                :run-id run-id
                                :status status
                                :queued-commits (count queue)
                                :elapsed-ms (- now last-progress-at)
                                :can-edit (dm/get-in state [:permissions :can-edit])
                                :read-only (dm/get-in state [:workspace-global :read-only?])
                                :preview-id (dm/get-in state [:workspace-global :preview-id])
                                :render-context-lost? (dm/get-in state [:render-state :lost]))]
        (errors/submit-report :event-name "handled-exception"
                              :hint hint
                              :report (fn [] (errors/generate-report cause))
                              :cause cause)))))

(defn- check-persistence
  []
  (ptk/reify ::check-persistence
    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [status queue last-progress-at stall-reported]} (:persistence state)
            now (inst-ms (ct/now))]
        (when (and (#{:pending :saving :retrying} status)
                   (seq queue)
                   last-progress-at
                   (not stall-reported)
                   (> (- now last-progress-at) saving-stall-timeout-ms))
          (rx/of (report-stalled-persistence now)))))))

(defn- get-preview-file-id
  [state]
  (when (get-in state [:workspace-global :preview-id])
    (:current-file-id state)))

(defn- previewing-file?
  [state file-id]
  (and (some? file-id) (= file-id (get-preview-file-id state))))

(defn- get-live-file-path
  [state file-id]
  (if (previewing-file? state file-id)
    [:workspace-versions :backup]
    [:files file-id]))

(defn- get-live-file
  [state file-id]
  (get-in state (get-live-file-path state file-id)))

(defn library-link-current?
  "Checks a link scope and, for a load result, its optional load order."
  [state file-id {:keys [library-consumer load-id library-link-id library-link-confirmation-id library-load-order] :as scope}]
  (let [file (get-live-file state file-id)]
    (and (some? library-consumer)
         (= library-consumer (:current-file-id state) (:library-of file))
         (= load-id (:workspace-load-id state))
         (= library-link-id (:library-link-id file))
         (or (not (contains? scope :library-link-confirmation-id))
             (= library-link-confirmation-id (get-in state [:workspace-library-link-confirmations file-id])))
         (or (nil? library-load-order)
             (= library-load-order (get-in state [:workspace-library-load-orders file-id] 0))))))

(defn- update-file-revn
  [file-id revn]
  (ptk/reify ::update-file-revn
    ptk/UpdateEvent
    (update [_ state]
      (d/update-in-when state (get-live-file-path state file-id) update :revn max revn))

    ptk/EffectEvent
    (effect [_ _ _]
      (swap! revn-data update file-id (fnil max 0) revn))))

(defn- remember-remote-changes
  [pstate file-id revn changes]
  (let [number (inc (:remote-seq pstate 0))]
    (cond-> (-> pstate
                (assoc :remote-seq number)
                (update-in [:remote-revn file-id] (fnil max revn) revn))
      (seq (pcm/pending-commits pstate file-id))
      (update-in [:remote-changes file-id] (fnil conj [])
                 {:seq number :changes changes}))))

(defn- record-remote-changes
  "Numbers a remote commit, keeps the highest revision received per file
  (`:remote-revn`) and, while `file-id` has pending commits, keeps its
  changes for a rollback to apply again."
  [file-id revn changes]
  (ptk/reify ::record-remote-changes
    IDeref
    (-deref [_] {:file-id file-id :revn revn})

    ptk/UpdateEvent
    (update [_ state]
      (update state :persistence remember-remote-changes file-id revn changes))))

(defn- get-file-order
  [state file-id]
  (let [{:keys [vern revn]} (get-live-file state file-id)
        order (get-in state [:persistence :file-order file-id])]
    (if (and order (= (or vern 0) (:vern order)))
      (cond-> order
        (> (or revn 0) (:latest order)) (assoc :latest revn :gap true))
      (porder/loaded (or vern 0) (or revn 0)))))

(defn- get-library-restore
  [state file-id]
  (let [notice (get-in state [:persistence :library-restores file-id])]
    (when (library-link-current? state file-id notice)
      notice)))

(defn- get-library-observation
  [state file-id]
  (let [observation (::library-observation (get-live-file state file-id))]
    (when (library-link-current? state file-id observation)
      observation)))

(defn- observe-unloaded-library
  [state file-id revn]
  (let [{:keys [data library-of library-link-id]} (get-live-file state file-id)
        load-id (:workspace-load-id state)]
    (if (and (nil? data) (some? library-of) (some? load-id)
             (= library-of (:current-file-id state)))
      (assoc-in state [:files file-id ::library-observation]
                {:library-consumer library-of :load-id load-id :library-link-id library-link-id
                 :minimum (max revn (:minimum (get-library-observation state file-id) 0))})
      state)))

(defn reconcile-inventory-metadata
  [previous before after]
  ;; Another inventory or sync may have changed the live entry during the read.
  (reduce (fn [metadata k]
            (assoc metadata k (if (= (get before k) (get previous k))
                                (get after k)
                                (get previous k))))
          {}
          [:is-indirect :synced-at :deleted-at]))

(defn- get-refreshed-library-metadata
  [previous file]
  (when-let [{:keys [before after]} (::library-inventory (meta file))]
    (reconcile-inventory-metadata previous before after)))

(defn- get-linked-library-metadata
  [state {:keys [id revn vern] :as file}]
  (let [previous    (get-live-file state id)
        observation (get-library-observation state id)]
    (cond-> (merge (select-keys previous [:library-of :library-link-id :synced-at :is-indirect])
                   (get-refreshed-library-metadata previous file))
      (and (= vern (:vern previous)) (::restored-library-at previous))
      (assoc ::restored-library-at (::restored-library-at previous))

      (> (:minimum observation 0) (or revn 0))
      (assoc ::library-observation observation))))

(defn- covers-library-restore?
  [{:keys [revn vern previous-vern]} file]
  (let [file-revn (:revn file)
        file-vern (:vern file)]
    (and (some? revn)
         (some? (:data file))
         (int? file-revn)
         (int? file-vern)
         (if (= revn file-revn)
           (= vern file-vern)
           (and (> file-revn revn) (not= previous-vern file-vern))))))

(defn prepare-file-load
  "Before replaying local edits, drop unsent compensation unless the loaded
  revision is already a proven base. Returns [state compensation-skipped]."
  [state {:keys [id vern revn]}]
  (if (and (some? vern) (some? revn)
           (let [order (get-file-order state id)]
             (not (and (= vern (:vern order))
                       (porder/proven-base? order revn)))))
    (let [pstate  (:persistence state)
          trimmed (pcm/without-unsent-compensations pstate id vern (complement ::request-id))]
      [(assoc state :persistence (pcm/mark-undo-uncertain trimmed id vern))
       (not= pstate trimmed)])
    [state false]))

(defn notify-kept-compensations
  []
  (ptk/reify ::notify-kept-compensations
    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [links tag]} (:notification state)]
        (rx/of
         (ntf/show (cond-> {:content (tr "errors.save-rejected-kept-saved-changes")
                            :type :toast
                            :level :warning
                            :timeout nil
                            :tag kept-rejected-tag}
                     (and (seq links) (contains? #{rejected-tag repaired-rejected-tag kept-rejected-tag} tag))
                     (assoc :links links))))))))

(defn file-base-loaded
  "Starts the proof of revision order from a freshly read file, not the
  greatest revision received over WebSocket."
  [state {:keys [id vern revn] :as file}]
  (if (and (some? vern) (some? revn))
    (let [request  (get-in state [:persistence :reconciliations id])
          deferred (get-in state [:persistence :preview-effects id])
          ;; A library read keeps owning the confirmed POST across a link
          ;; load. Its own result or Retry decides how to settle that POST.
          replaced? (and request (nil? (:library-consumer request)) (not= vern (:vern request)))]
      (cond-> (-> state
                  (assoc-in [:persistence :file-order id]
                            (cond-> (assoc (porder/loaded vern revn) :base-id (uuid/next))
                              (::fresh-file-read (meta file))
                              (assoc :incremental-base true)))
                  (update :persistence d/update-in-when [:remote-revn] dissoc id)
                  (update :persistence d/update-in-when [:rebase-recoveries] dissoc id))
        (= id (get-in state [:persistence :catch-up :file-id]))
        (update :persistence dissoc :catch-up)
        replaced? (update-in [:persistence :reconciliations] dissoc id)
        (and deferred (not= vern (:vern deferred)))
        (update-in [:persistence :preview-effects] dissoc id)
        (and replaced? (:entry-id request))
        (d/update-in-when [:persistence :index (:entry-id request)] assoc ::acknowledged true)))
    state))

(defn- get-save-head
  [state file-id]
  (let [{:keys [queue index]} (:persistence state)
        entry (get index (peek queue))]
    (when (= file-id (:file-id entry))
      entry)))

(defn- waiting-save
  [state file-id]
  (let [entry (get-save-head state file-id)]
    (when (::save-result entry)
      entry)))

(defn- save-attempt-current?
  [state entry-id request-id]
  (let [{:keys [queue index]} (:persistence state)]
    (and (some? request-id)
         (= entry-id (peek queue))
         (= request-id (get-in index [entry-id ::request-id])))))

(defn- save-base-current?
  [state {:keys [base-proven base-id load-id vern]} order]
  (and base-proven
       (= base-id (:base-id order))
       (= vern (:vern order))
       (= load-id (:workspace-load-id state))))

(defn- record-applied-message
  [state {:keys [file-id revn vern repaired changes modified-at] :as message}]
  (let [order (porder/applied (get-file-order state file-id) message)]
    (-> state
        (assoc-in [:persistence :file-order file-id] order)
        (update :persistence remember-remote-changes file-id revn changes)
        (cond-> repaired (update :persistence pcm/mark-undo-uncertain file-id vern))
        (dsh/update-file file-id #(cond-> (assoc % :revn (:latest order))
                                    modified-at (assoc :modified-at modified-at))))))

(defn- catch-up-enabled?
  []
  (contains? cf/flags :file-catch-up))

(defn- get-rebase-recovery
  [state file-id]
  (when-let [demand (get-in state [:persistence :rebase-recoveries file-id])]
    (let [order (get-file-order state file-id)]
      (when (and (= (:load-id demand) (:workspace-load-id state))
                 (= (:base-id demand) (:base-id order))
                 (= (:vern demand) (:vern order)))
        demand))))

(defn- get-rebase-scope
  [demand]
  (select-keys demand [:load-id :base-id :vern]))

(defn- admission-rejected?
  "Admission rejected this attempt, and no earlier attempt can have written."
  [entry]
  (and (::failed-before-write entry) (not (::uncertain entry))))

(defn- get-admission-recovery
  [state {:keys [file-id file-vern] :as entry}]
  (when (admission-rejected? entry)
    (when-let [demand (get-rebase-recovery state file-id)]
      (when (= file-vern (:vern demand))
        demand))))

(defn- merge-read-demand
  [demand {:keys [minimum repairs library-change check-restore restore
                  restore-minimum rollback-targets]}]
  (cond-> (update demand :minimum (fnil max 0) (or minimum 0))
    (seq repairs) (update :repairs (fnil into #{}) repairs)
    library-change (assoc :library-change true)
    check-restore (assoc :check-restore true)
    restore-minimum (update :restore-minimum #(merge-with max % restore-minimum))
    rollback-targets (update :rollback-targets #(merge-with into % rollback-targets))
    ;; An unordered notice must not replace the identity of a known restore.
    (and restore (>= (:revn restore -1) (get-in demand [:restore :revn] -1)))
    (assoc :restore restore)))

(defn- defer-rebase-recovery
  [state file-id options]
  (let [{:keys [base-id vern]} (get-file-order state file-id)
        demand (get-rebase-recovery state file-id)]
    (assoc-in state [:persistence :rebase-recoveries file-id]
              (merge-read-demand (assoc demand :base-id base-id :vern vern
                                        :load-id (:workspace-load-id state))
                                 options))))

(defn- get-move-undo-parents
  [pending]
  (into {}
        (keep (fn [{:keys [id undo-changes]}]
                (let [paths (into #{}
                                  (keep (fn [{:keys [type page-id parent-id]}]
                                          (when (and (= :mov-objects type) page-id)
                                            [:pages-index page-id :objects parent-id :shapes])))
                                  undo-changes)]
                  (when (seq paths)
                    [id paths]))))
        pending))

(defn- remote-changes-applied
  [file-id {:keys [session-id changes]}]
  (ptk/data-event ::dch/remote-changes-applied
                  {:file-id file-id :session-id session-id :source :remote :redo-changes changes}))

(defn apply-remote-message
  "Installs a file or library message, or reads a fresh base if that
  message would make the loaded data go backwards. After installation, call
  `effects` with the state from just before the delta was applied."
  [{:keys [file-id revn vern repaired repair-base-revn revision-ids library-change] :as message} effects]
  (let [decision (volatile! :ignore)
        previous (volatile! nil)
        library? (= :library-change (:type message))
        repairs  (when (and repaired (not library?)) #{[revn (peek revision-ids)]})]
    (dch/rebase-commits
     file-id
     {:before
      (when library?
        (fn [state]
          (if (get-library-restore state file-id)
            (let [path [:persistence :reconciliations file-id]]
              (cond-> (update-in state [:persistence :library-restores file-id :minimum] max revn)
                (library-link-current? state file-id (get-in state path))
                (update-in path #(cond-> (update % :minimum max revn)
                                   library-change (assoc :library-change true)))))
            (observe-unloaded-library state file-id revn))))
      :prepare
      (fn [state]
        (let [order   (get-file-order state file-id)
              vern    (:vern order)
              message (assoc message :vern (get message :vern vern))
              pending (pcm/pending-commits (:persistence state) file-id vern)
              request (get-in state [:persistence :reconciliations file-id])
              base-id (:base-id order)
              changes (:changes message)
              order-decision (porder/decision order message library?)
              recovery (get-rebase-recovery state file-id)
              skip-rebase (and (= :apply order-decision)
                               (= vern (:vern message))
                               (not (or request recovery library? library-change repaired repair-base-revn))
                               base-id
                               (replay/separate-pages? pending changes)
                               (replay/safe-pending? (:data (get-live-file state file-id)) pending changes
                                                     (get-in state [:persistence :remote-changes file-id])
                                                     base-id))
              undo (when-not skip-rebase pending)
              action  (cond
                        (and library? (get-library-restore state file-id))
                        :observe-library-restore

                        (and (not= vern (:vern message)) (> revn (:latest order))
                             (or (catch-up-enabled?) (:check-restore request) (:check-restore recovery))
                             (not library?)
                             (= file-id (:current-file-id state)))
                        :restore

                        ;; Only raise the floor of a library read already requested by a save.
                        (and library? (not= vern (:vern message)) (> revn (:latest order))
                             (:entry-id request) (:library-consumer request)
                             (= (:load-id request) (:workspace-load-id state))
                             (= (:library-consumer request) (:current-file-id state)
                                (:library-of (get-live-file state file-id))))
                        :observe-library-save-read

                        (not= vern (:vern message)) :ignore
                        (= :ignore order-decision) :ignore
                        request :reconcile
                        (or recovery
                            (and (= :apply order-decision) base-id
                                 (some #(= base-id (:stale-move-base %)) undo)))
                        :rebase-recovery
                        (and (catch-up-enabled?)
                             (= file-id (:current-file-id state))
                             (= :reconcile order-decision)
                             (> revn (inc (:latest order)))
                             (not (or library? library-change repaired repair-base-revn
                                      (previewing-file? state file-id)))
                             (:incremental-base order))
                        :catch-up
                        (and (= :apply order-decision)
                             (or (previewing-file? state file-id)
                                 (some :undo-uncertain pending)
                                 (and (or repaired repair-base-revn)
                                      (some :compensation pending))))
                        :reconcile
                        :else order-decision)]
          (vreset! decision action)
          (when (= :apply action)
            (when effects (vreset! previous state))
            (let [parents (when (and base-id (not (or library? repaired repair-base-revn))
                                     (= file-id (:current-file-id state)))
                            (get-move-undo-parents undo))
                  stale   (volatile! #{})]
              (cond-> {:undo undo
                       :remote changes
                       :redo undo
                       :separate-steps true
                       :on-applied (fn [state]
                                     (cond-> (record-applied-message state message)
                                       (seq @stale)
                                       (update :persistence pcm/mark-stale-move-undo file-id vern base-id @stale)))}
                (seq parents)
                (assoc :observe-remote-step
                       (fn [before after]
                         (vswap! stale into
                                 (keep (fn [[id paths]]
                                         (when (some #(not= (get-in before %) (get-in after %)) paths)
                                           id)))
                                 parents))))))))
      :on-skipped
      (fn [state]
        (cond-> state
          (= :rebase-recovery @decision)
          (defer-rebase-recovery file-id {:minimum revn :repairs repairs
                                          :library-change library-change})

          (= :restore @decision)
          (d/update-in-when [:persistence :reconciliations file-id]
                            #(merge-read-demand % {:check-restore true :restore-minimum {vern revn}}))
          (contains? #{:reconcile :observe-library-save-read} @decision)
          (d/update-in-when [:persistence :reconciliations file-id]
                            #(cond-> (update % :minimum max revn)
                               library-change (assoc :library-change true)))))
      :after
      (fn [state outcome]
        (let [waiting (waiting-save state file-id)
              scope   (when repairs {:file-id file-id :load-id (:workspace-load-id state) :vern vern})]
          (cond
            (= :rebase-recovery @decision)
            (let [demand (get-rebase-recovery state file-id)]
              (cond
                (nil? demand) (rx/empty)
                waiting (rx/of (settle-opt-in (:id waiting)))
                :else (rx/of (reconcile-file file-id {:rebase-scope (get-rebase-scope demand)}))))

            (= :restore @decision)
            (rx/of (reconcile-file file-id {:check-restore true :restore-minimum {vern revn}
                                            :load-id (:workspace-load-id state)}))

            (= :catch-up @decision)
            (rx/of (request-catch-up file-id (:workspace-load-id state) {:minimum revn}))

            (or (= :failed outcome) (= :reconcile @decision))
            (rx/of (reconcile-file file-id {:minimum revn :repairs repairs
                                            :library-change library-change}))

            (= :applied outcome)
            (rx/concat
             (rx/of (ptk/data-event ::record-remote-changes {:file-id file-id :revn revn})
                    (remote-changes-applied file-id message))
             (if repairs
               (rx/of (notify-file-repairs scope repairs false))
               (rx/empty))
             (if effects (effects @previous) (rx/empty))
             (if (and waiting (not (:confirmed waiting)))
               (rx/of (settle-opt-in (:id waiting)))
               (rx/empty)))

            (and repairs (= :ignore @decision))
            (rx/of (notify-file-repairs scope repairs true))

            :else
            (rx/empty))))})))

(defn- stale-commit?
  "True when `commit` was made on another version of its file than the
  loaded one, which a peer's restore replaced: its changes are not in the
  local data and the server refuses them. A file loaded with no version
  known is never stale."
  [state {:keys [file-id file-vern]}]
  (let [vern (:vern (get-live-file state file-id))]
    (and (some? vern)
         (not= vern file-vern))))

(defn- mark-confirmed
  [state entry-id]
  (if entry-id
    (d/update-in-when state [:persistence :index entry-id]
                      #(-> % (assoc :confirmed true) (dissoc ::save-result ::rollback-pending)))
    state))

(defn- protect-unsettled-undo
  [state {:keys [file-id file-vern] :as entry}]
  (if (::save-result entry)
    (update state :persistence
            #(-> %
                 (pcm/mark-undo-uncertain file-id file-vern)
                 (pcm/without-unsent-compensations file-id file-vern (complement ::request-id))))
    state))

(defn- get-reconciliation
  [state file-id]
  (get-in state [:persistence :reconciliations file-id]))

(defn retry-after-file-read
  "Recheck an expired backoff after installing the head's file or removing
  its unavailable link, without starting a new retry episode."
  [{:keys [persistence]} file-id]
  (let [{:keys [queue index status suspended retry-token retry-for retry-after-read]} persistence]
    (when (and (= :retrying status)
               (not suspended)
               retry-token
               (= retry-token retry-after-read)
               (= retry-for (peek queue))
               (= file-id (get-in index [retry-for :file-id]))
               (not (contains? (:reconciliations persistence) file-id)))
      (persist-commit retry-for {:token retry-token}))))

(defn- reconciliation-request-current?
  [state file-id {:keys [token load-id]}]
  (and (= token (:token (get-reconciliation state file-id)))
       (= load-id (:workspace-load-id state))))

(defn- owns-confirmed-head?
  [{:keys [persistence]} file-id {:keys [entry-id vern]}]
  (let [head (get-in persistence [:index entry-id])]
    (and entry-id
         (= entry-id (peek (:queue persistence)))
         (= file-id (:file-id head))
         (= vern (:file-vern head))
         (:confirmed head))))

(defn- library-reconciliation?
  [request]
  (some? (:library-consumer request)))

(defn- library-save-reconciliation?
  [{:keys [library-consumer entry-id]}]
  (and (some? library-consumer) (some? entry-id)))

(defn- owns-library-reconciliation?
  [state file-id {:keys [library-consumer load-id] :as pending}]
  (and (= library-consumer (:current-file-id state))
       (= load-id (:workspace-load-id state))
       (owns-confirmed-head? state file-id pending)))

(defn- finish-reconciliation
  [state file-id]
  (update state :persistence
          #(-> %
               (update :reconciliations dissoc file-id)
               (settle-empty-pending))))

(defn- install-reconciled-file
  [state {:keys [id vern revn] :as file}]
  (let [order    (get-file-order state id)
        pending  (pcm/pending-commits (:persistence state) id vern)
        data     (reduce (fn [data {:keys [redo-changes]}]
                           (cpc/process-changes data redo-changes false))
                         (:data file)
                         pending)]
    (-> state
        (assoc-in (get-live-file-path state id)
                  (merge file (get-linked-library-metadata state file) {:data data}))
        (file-base-loaded file)
        (cond-> (= vern (:vern order))
          (update-in [:persistence :file-order id] merge (porder/recovered order revn)))
        (update :persistence pcm/mark-undo-uncertain id vern)
        (update :persistence d/update-in-when [:remote-changes] dissoc id)
        (finish-reconciliation id))))

(defn- reconciliation-retry-options
  [pending]
  (cond-> {:retry true}
    (library-reconciliation? pending)
    (merge (select-keys pending [:token :load-id :library-link-id]))))

(defn- refresh-reconciliation-notice
  []
  (ptk/reify ::refresh-reconciliation-notice
    ptk/WatchEvent
    (watch [_ state _]
      (let [failed  (into []
                          (remove (comp :loading val))
                          (get-in state [:persistence :reconciliations]))
            current? (fn [[file-id _]] (= file-id (:current-file-id state)))
            named    (or (some (fn [[file-id :as entry]]
                                 (when (and (not (current? entry))
                                            (some? (dm/get-in state [:files file-id :name])))
                                   entry))
                               failed)
                         (first failed))
            retry    (fn []
                       (apply st/emit!
                              (mapv (fn [[file-id pending]]
                                      (reconcile-file file-id
                                                      (reconciliation-retry-options pending)))
                                    failed)))]
        (if (seq failed)
          (let [[file-id _] named
                file-name   (when (and (not= file-id (:current-file-id state))
                                       (some? (dm/get-in state [:files file-id :name])))
                              (dm/get-in state [:files file-id :name]))]
            (rx/of
             (ntf/show {:content (if file-name
                                   (tr "errors.save-reconciliation-failed-in-file" file-name)
                                   (tr "errors.save-reconciliation-failed"))
                        :type :toast
                        :level :warning
                        :timeout nil
                        :tag :persistence-reconciliation-failed
                        :links [{:label (tr "labels.retry")
                                 :callback retry}]})))
          (rx/of (ntf/hide :tag :persistence-reconciliation-failed)))))))

(declare drop-file-commits)
(declare persistence-failed)

(defn- file-commit-id
  "The entry that owns a failed reconciliation: its own entry, or the first
  queued commit of the file."
  [state file-id]
  (or (some-> (get-reconciliation state file-id) :entry-id)
      (some #(when (= file-id (get-in state [:persistence :index % :file-id])) %)
            (:queue (:persistence state)))))

(defn- abandon-reconciliation
  "Ends a reconciliation whose read failed terminally. `release?` drops the
  file's queued commits when the error handler replaces the workspace; the
  other group keeps them and records the save failure. Both rethrow the
  cause so the global handler shows its page, flash or modal."
  [file-id release? cause]
  (let [commit-id (volatile! nil)]
    (ptk/reify ::abandon-reconciliation
      ptk/UpdateEvent
      (update [_ state]
        (vreset! commit-id (file-commit-id state file-id))
        (cond-> (update-in state [:persistence :reconciliations] dissoc file-id)
          release? (update :persistence drop-file-commits file-id)))

      ptk/WatchEvent
      (watch [_ _ _]
        (rx/concat
         (if release?
           (rx/of (run-persistence-task))
           (if-let [id @commit-id]
             (rx/of (persistence-failed id cause))
             (rx/empty)))
         (rx/throw cause))))))

(defn- failed-restore-attempt?
  [state {:keys [id] :as head}]
  (let [attempt     (::request-id head)
        pstate      (:persistence state)
        classified? (= attempt (::failed-for-other-link head))]
    (and (save-attempt-current? state id attempt)
         (or classified? (= attempt (:request-id (::failed-for-restore head))))
         (not (contains? @active-requests attempt))
         (not (or (:confirmed head) (::save-result head) (::acknowledged head)))
         (or (not= :error (:status pstate))
             (and classified? (= id (get-in pstate [:error :commit-id])))))))

(defn- take-restore-save-failure
  "Hands an installed same-version read's failed POST back to the save path."
  [file-id {:keys [id] :as head}]
  (let [resumed (volatile! nil)
        failure (::failed-for-restore head)]
    (ptk/reify ::take-restore-save-failure
      ptk/UpdateEvent
      (update [_ state]
        (let [current (get-save-head state file-id)]
          (if (and (= id (:id current))
                   (= failure (::failed-for-restore current))
                   (failed-restore-attempt? state current)
                   (library-link-current? state file-id failure)
                   (not (stale-commit? state current))
                   (nil? (get-library-restore state file-id))
                   (nil? (get-reconciliation state file-id)))
            (do (vreset! resumed failure)
                (update-in state [:persistence :index id] dissoc ::failed-for-restore))
            state)))

      ptk/WatchEvent
      (watch [_ _ _]
        (when-let [{:keys [cause elapsed-ms]} @resumed]
          (rx/of (classify-save-failure id cause elapsed-ms)))))))

(defn- continue-after-file-read
  [state file-id entry-id same-version-restore?]
  (let [{:keys [id] :as head} (get-save-head state file-id)
        replaced-attempt?
        (fn [state]
          (let [current (get-save-head state file-id)]
            (and (= id (:id current))
                 (= (::request-id head) (::request-id current))
                 (failed-restore-attempt? state current)
                 (stale-commit? state current))))]
    (cond
      entry-id
      (rx/of (commit-persisted {:id entry-id :file-id file-id}))

      (replaced-attempt? state)
      (rx/of (discard-commit id replaced-attempt?))

      (and same-version-restore?
           (failed-restore-attempt? state head)
           (library-link-current? state file-id (::failed-for-restore head)))
      (rx/of (take-restore-save-failure file-id head))

      (= :retrying (get-in state [:persistence :status]))
      (if-let [retry (retry-after-file-read state file-id)]
        (rx/of retry)
        (rx/empty))

      (or (seq (get-in state [:persistence :queue]))
          (= :saving (get-in state [:persistence :status])))
      (rx/of (run-persistence-task))

      :else
      (rx/empty))))

(defn- settle-detached-library
  [state file-id entry-id]
  (rx/concat (continue-after-file-read state file-id entry-id false)
             (rx/of (refresh-reconciliation-notice))))

(defn- get-token-input
  "The live consumer's base font size and active sets from its effective token source."
  [state]
  (let [workspace-data (:data (get-live-file state (:current-file-id state)))
        source-id      (cfo/get-effective-tokens-source workspace-data)
        source-data    (:data (get-live-file state source-id))]
    [(d/parse-double (ctf/get-base-font-size workspace-data) 16)
     (dsh/get-token-resolution-input (cfo/get-tokens-status workspace-data)
                                     (cfo/get-tokens-lib source-data))]))

(defn- get-missing-thumbnail-ids
  "The server data, not pending local edits, determines what can be deleted."
  [state {:keys [id data]}]
  (into #{}
        (comp (filter #(thc/file-id? % id))
              (filter (fn [object-id]
                        (let [{:keys [page-id frame-id]} (thc/parse-object-id object-id)]
                          (nil? (dm/get-in data [:pages-index page-id :objects frame-id]))))))
        (keys (:thumbnails state))))

(defn- defer-preview-effects
  [state file-id {:keys [load-id vern rollback-targets library-change]} token-input]
  (let [path [:persistence :preview-effects file-id]
        old  (get-in state path)
        old  (when (and (= load-id (:load-id old)) (= vern (:vern old))) old)]
    (assoc-in state path {:load-id load-id :vern vern
                          :token-input (if old (:token-input old) token-input)
                          :library-change (or library-change (:library-change old))
                          :rollback-targets (merge-with into (:rollback-targets old) rollback-targets)})))

(defn finish-preview-effects
  "Delivers deferred effects once the backed-up live file is visible again."
  [file-id]
  (let [effects (volatile! nil)]
    (ptk/reify ::finish-preview-effects
      ptk/UpdateEvent
      (update [_ state]
        (let [{:keys [load-id vern token-input] :as deferred}
              (get-in state [:persistence :preview-effects file-id])
              file (get-live-file state file-id)]
          (if (and deferred (not (previewing-file? state file-id)))
            (do
              (when (and (= file-id (:current-file-id state))
                         (= load-id (:workspace-load-id state))
                         (= vern (:vern file))
                         (some? (:data file)))
                (vreset! effects
                         (-> (dissoc deferred :token-input)
                             (assoc :file-id file-id
                                    :tokens-changed (not= token-input (get-token-input state))))))
              (update-in state [:persistence :preview-effects] dissoc file-id))
            state)))

      ptk/WatchEvent
      (watch [_ _ _]
        (if-let [{:keys [rollback-targets] :as effects} @effects]
          (rx/concat
           (if rollback-targets
             (rx/of (ptk/data-event ::rolled-back rollback-targets))
             (rx/empty))
           (rx/of (ptk/event ::dw/reconciled-library-effects (dissoc effects :rollback-targets))))
          (rx/empty))))))

(defn- unsaved-version?
  [{:keys [persistence]} file-id vern]
  (let [{:keys [queue index buffer]} persistence
        matches? #(and (= file-id (:file-id %)) (= vern (:file-vern %)))]
    (or (some matches? buffer)
        (some (fn [id]
                (let [entry (get index id)]
                  (and (matches? entry) (seq (:commits entry))
                       (not (or (:confirmed entry) (::acknowledged entry)
                                (::save-result entry))))))
              queue))))

(defn- prepare-reconciled-view
  [state installed file-id pending outcome]
  (let [preview          (previewing-file? state file-id)
        consumer-id      (:current-file-id state)
        consumer         (get-live-file state consumer-id)
        linked?          (and consumer-id (= consumer-id (:library-of (get-live-file state file-id))))
        consumer-preview (previewing-file? state consumer-id)
        context          {:file-id consumer-id :load-id (:load-id pending) :vern (:vern consumer)}
        relevant?        (or (= file-id consumer-id)
                             (= file-id (cfo/get-effective-tokens-source (:data consumer))))
        token-input      (when (or relevant? (and linked? consumer-preview))
                           (get-token-input state))]
    (vreset! outcome
             (assoc pending :installed true
                    :preview preview
                    :consumer-context context
                    :tokens-changed (and relevant? (not consumer-preview)
                                         (not= token-input (get-token-input installed)))))
    (cond
      preview (defer-preview-effects installed file-id pending token-input)
      (and linked? consumer-preview)
      (defer-preview-effects installed consumer-id (assoc context :library-change true) token-input)
      :else installed)))

(defn- fail-reconciliation
  [state file-id pending outcome]
  (vreset! outcome pending)
  (assoc-in state [:persistence :reconciliations file-id] (assoc pending :loading false)))

(defn- notify-save-repairs
  [scope repairs]
  ;; A rejection report shows its toast asynchronously. Let it install
  ;; before folding the repair into the same notice with its report link.
  (->> (rx/of (notify-file-repairs scope repairs false))
       (rx/observe-on :async)))

(defn- install-same-version-read
  [state {:keys [id vern] :as file} pending outcome]
  (let [pstate    (:persistence state)
        trimmed   (pcm/without-unsent-compensations pstate id vern (complement ::request-id))
        installed (install-reconciled-file (assoc state :persistence trimmed) file)
        current?  (= id (:current-file-id state))]
    (prepare-reconciled-view state installed id
                             (assoc pending
                                    :missing-thumbnail-ids (when (and current? (not (previewing-file? state id)))
                                                             (get-missing-thumbnail-ids state file))
                                    :compensation-skipped (or (:compensation-skipped pending)
                                                              (not= pstate trimmed))
                                    :edited (when current?
                                              (dsh/lookup-shape state (get-in state [:workspace-local :edition]))))
                             outcome)))

(defn- replace-reconciled-library
  [state {:keys [id vern] :as file} {:keys [load-id entry-id] :as pending} outcome]
  (try
    (let [pstate     (:persistence state)
          restore-at (:noticed-at (get-library-restore state id))
          trimmed    (pcm/without-unsent-compensations pstate id vern (complement ::request-id))
          installed  (-> (assoc state :persistence trimmed)
                         (forget-other-versions file)
                         (install-reconciled-file file)
                         (cond-> restore-at
                           (assoc-in [:files id ::restored-library-at] restore-at))
                         (update-in [:persistence :library-restores] dissoc id)
                         (dwu/forget-other-file-versions id vern))]
      ;; Carry the new scope, not the replaced versions' repairs or rollback targets.
      (prepare-reconciled-view state installed id
                               {:load-id load-id :vern vern :entry-id entry-id
                                :library-change true
                                :compensation-skipped (not= pstate trimmed)}
                               outcome))
    (catch :default cause
      (log/wrn :hint "unable to replay pending changes on reconciled library"
               :file-id (str id) :cause cause)
      (fail-reconciliation state id pending outcome))))

(defn- publish-reconciled-view
  [state file-id {:keys [preview load-id vern tokens-changed consumer-context
                         missing-thumbnail-ids library-change edited compensation-skipped]}]
  (rx/concat
   (when-not preview
     (rx/of (ptk/event ::dw/reconciled-file {:file-id file-id :load-id load-id :vern vern
                                             :tokens-changed tokens-changed
                                             :consumer-context consumer-context
                                             :missing-thumbnail-ids missing-thumbnail-ids
                                             :library-change library-change})))
   (when (and (not preview) (= file-id (:current-file-id state)))
     (rx/of (prune-removed-shapes edited)))
   (when compensation-skipped
     (rx/of (notify-kept-compensations)))))

(defn- plugin-read-waits-for-save?
  [state file-id vern]
  (let [head (get-save-head state file-id)]
    (or (get-reconciliation state file-id)
        (and (= vern (:file-vern head))
             (or (::request-id head) (::save-result head) (:confirmed head))))))

(defn reconcile-plugin-restore-read
  "Use an already fetched same-version plugin restore read without replacing
   undo history. A GET can include an in-flight POST, but cannot acknowledge
   it. Wait for the regular save path before replaying pending edits."
  [{:keys [id vern revn] :as file} current? finish]
  (let [outcome (volatile! nil)
        scope?  (fn [state]
                  (and (current? state) (= id (:current-file-id state))
                       (= vern (:vern (get-live-file state id)))))
        resume  (fn [ready?]
                  (->> (rx/from-atom st/state {:emit-current-value? true})
                       (rx/filter #(or (not (scope? %)) (ready? %)))
                       (rx/take 1)
                       (rx/filter scope?)
                       (rx/observe-on :asap)
                       (rx/map (fn [_] (reconcile-plugin-restore-read file current? finish)))))]
    (ptk/reify ::reconcile-plugin-restore-read
      ptk/UpdateEvent
      (update [_ state]
        (if (scope? state)
          (let [live    (get-live-file state id)
                minimum (:latest (get-file-order state id))]
            (cond
              (<= revn (:revn live))
              (finish state)

              (plugin-read-waits-for-save? state id vern)
              (do (vreset! outcome :wait-save) state)

              (< revn minimum)
              (do (vreset! outcome :read-again) state)

              :else
              (try
                (finish (install-same-version-read state file
                                                   {:load-id (:workspace-load-id state) :vern vern}
                                                   outcome))
                (catch :default cause
                  (log/wrn :hint "unable to replay pending changes on plugin restore read"
                           :file-id (str id) :cause cause)
                  (vreset! outcome :read-again)
                  state))))
          state))

      ptk/WatchEvent
      (watch [_ state _]
        (let [result @outcome]
          (cond
            (= :wait-save result)
            (resume #(not (plugin-read-waits-for-save? % id vern)))

            (= :read-again result)
            (rx/concat
             (rx/of (reconcile-file id {:load-id (:workspace-load-id state) :minimum revn}))
             (resume #(>= (:revn (get-live-file % id)) revn)))

            (map? result)
            (publish-reconciled-view state id result)

            :else (rx/empty)))))))

(defn- reconciliation-result
  [file-id request file]
  (let [outcome (volatile! nil)]
    (ptk/reify ::reconciliation-result
      IDeref
      (-deref [_]
        (when (and @outcome (not (:retry-library @outcome)))
          {:file-id file-id :link-id (:library-link-id request)
           :load-id (:load-id request) :installed (boolean (:installed @outcome))}))

      ptk/UpdateEvent
      (update [_ state]
        (let [{:keys [entry-id vern] :as pending} (get-reconciliation state file-id)
              previous      (get-live-file state file-id)
              library-restore (get-library-restore state file-id)
              order         (get-file-order state file-id)
              library-save? (library-save-reconciliation? pending)
              read-vern     (get request :read-vern (:vern request))
              visible-vern  (:vern order)
              latest        (:latest order)
              pending       (cond-> pending library-save? (update :minimum max latest))
              path          [:persistence :reconciliations file-id]]
          (cond
            (not (reconciliation-request-current? state file-id request))
            state

            (and library-save?
                 (not (and (:loading pending)
                           (owns-library-reconciliation? state file-id pending))))
            state

            (and library-save?
                 (= (:library-consumer pending) (:library-of previous))
                 (or (not (library-link-current? state file-id pending))
                     (and (nil? library-restore) (not= read-vern visible-vern))))
            ;; Only the confirmed POST transfers to the new link, never the
            ;; outcome of a GET issued for the previous link.
            (let [updated (cond-> (assoc pending :loading false)
                            (not= vern visible-vern) (assoc :library-version-changed true))]
              (if (:library-read-retried pending)
                (do (vreset! outcome updated)
                    (assoc-in state path updated))
                (do (vreset! outcome {:retry-library (select-keys pending [:token :load-id :library-link-id])})
                    (assoc-in state path (assoc updated :library-read-retried true)))))

            (and (library-reconciliation? pending)
                 (or (not (library-link-current? state file-id pending))
                     (and (:terminal-library-error request) (nil? library-restore))))
            (do (vreset! outcome {:detached true :entry-id entry-id})
                (-> state
                    (cond-> (nil? library-restore)
                      (update-in [:persistence :library-restores] dissoc file-id))
                    (finish-reconciliation file-id)))

            library-restore
            (let [minimum (max (:minimum pending) latest (:minimum library-restore))]
              (cond
                (and (= file-id (:id file))
                     (covers-library-restore? library-restore file)
                     (>= (:revn file) minimum))
                (if (and (:data previous) (= visible-vern (:vern file) (:vern library-restore)))
                  ;; The initial load installed this version before the notice.
                  ;; Catch up to the observed revision without replacing it again.
                  (try
                    (-> (install-same-version-read state file
                                                   (assoc pending :library-change true :same-version-restore true)
                                                   outcome)
                        (assoc-in [:files file-id ::restored-library-at] (:noticed-at library-restore))
                        (update-in [:persistence :library-restores] dissoc file-id))
                    (catch :default cause
                      (log/wrn :hint "unable to replay pending changes on reconciled library"
                               :file-id (str file-id) :cause cause)
                      (fail-reconciliation state file-id pending outcome)))
                  (replace-reconciled-library state file pending outcome))

                (and (some? file) (< (:library-restore-retried pending -1) minimum))
                (do (vreset! outcome {:retry-library (select-keys pending [:token :load-id :library-link-id])})
                    (update-in state path assoc :minimum minimum
                               :library-restore-retried minimum :loading false))

                :else
                (fail-reconciliation state file-id pending outcome)))

            (or (not= read-vern visible-vern)
                (and (nil? (:data previous)) (not library-save?)))
            state

            :else
            (let [{:keys [minimum restore-minimum restore restore-retried]} pending
                  minimum     (max minimum latest)
                  restore-revn (reduce max 0 (vals restore-minimum))
                  restore-read (and (:check-restore pending)
                                    (= file-id (:current-file-id state) (:id file))
                                    (int? (:vern file)) (int? (:revn file))
                                    (some? (:data file)))
                  restored     (and restore-read (not= vern (:vern file)))
                  version-behind (and restore-read
                                      (or (< (:revn file) restore-revn)
                                          (and (= (:revn file) restore-revn)
                                               (seq restore-minimum)
                                               (not= restore-revn (get restore-minimum (:vern file))))))]
              (cond
                (and version-behind (not restore-retried))
                (do (vreset! outcome {:retry-restore true :load-id (:load-id pending)})
                    (assoc-in state [:persistence :reconciliations file-id :loading] false))

                (and restored (not version-behind) (>= (:revn file) minimum) (> (:revn file) latest))
                (let [details (:restore pending)
                      head    (waiting-save state file-id)
                      clean   (mark-confirmed state (:id head))
                      context {:file-id file-id :load-id (:load-id pending) :vern (:vern file)}
                      installed (-> (ptk/update (ptk/resolve ::dw/replace-restored-file file) clean)
                                    (forget-other-versions file)
                                    (file-base-loaded file))]
                  (vreset! outcome
                           {:replacement (assoc context :consumer-context context
                                                :tokens-changed (not= (get-token-input state) (get-token-input installed)))
                            :restore-props (assoc (if (= (:vern details) (:vern file))
                                                    (select-keys details [:fullname :label :date])
                                                    {})
                                                  :unsaved (boolean (unsaved-version? clean file-id vern)))})
                  installed)

                (and restore (nil? entry-id) (not restored) restore-read
                     (not version-behind) (= minimum latest (:revn file))
                     (empty? (:repairs pending)) (nil? (:rollback-targets pending)))
                (do (vreset! outcome {:unchanged true})
                    (finish-reconciliation state file-id))

                (and library-save?
                     (= file-id (:id file)) (some? (:data file))
                     (int? (:vern file)) (not= vern (:vern file))
                     (int? (:revn file)) (>= (:revn file) minimum)
                     (or (= visible-vern (:vern file)) (> (:revn file) latest)))
                (replace-reconciled-library state file pending outcome)

                (and (= file-id (:id file))
                     (= vern (:vern file))
                     (not (and library-save? (:library-version-changed pending)))
                     (not version-behind)
                     (some? (:data file))
                     (int? (:revn file))
                     (>= (:revn file) minimum))
                (try
                  (install-same-version-read state file pending outcome)
                  (catch :default cause
                    (log/wrn :hint "unable to replay pending changes on reconciled file"
                             :file-id (str file-id) :cause cause)
                    (fail-reconciliation state file-id pending outcome)))

                :else
                (fail-reconciliation state file-id pending outcome))))))

      ptk/WatchEvent
      (watch [_ state _]
        (if-let [{:keys [installed repairs entry-id load-id vern preview rollback-targets same-version-restore
                         replacement restore-props retry-restore retry-library detached unchanged]
                  :as result} @outcome]
          (cond
            retry-restore
            (rx/of (reconcile-file file-id {:retry true :restore-retried true :load-id load-id}))

            retry-library
            (rx/of (reconcile-file file-id (assoc retry-library :retry true)))

            replacement
            (rx/of (modal/show :file-restored restore-props)
                   (ptk/event ::dw/reconciled-file replacement)
                   (settle-replaced-head file-id true)
                   (refresh-reconciliation-notice))

            detached
            (settle-detached-library state file-id entry-id)

            unchanged
            (rx/concat (continue-after-file-read state file-id nil false)
                       (rx/of (refresh-reconciliation-notice)))

            installed
            (rx/concat
             (publish-reconciled-view state file-id result)
             (if (seq repairs)
               (let [scope {:file-id file-id :load-id load-id :vern vern}]
                 (if entry-id
                   (notify-save-repairs scope repairs)
                   (rx/of (notify-file-repairs scope repairs false))))
               (rx/empty))
             (if (and rollback-targets (not preview))
               (rx/of (ptk/data-event ::rolled-back rollback-targets))
               (rx/empty))
             (continue-after-file-read state file-id entry-id same-version-restore)
             (rx/of (refresh-reconciliation-notice)))
            :else (rx/of (refresh-reconciliation-notice)))
          (rx/empty))))))

(defn- get-save-repair
  [{:keys [repair written]}]
  (if repair
    [(:revn repair) (:id repair)]
    (some (fn [{:keys [id revn kind]}]
            (when (= :repair kind) [revn id]))
          written)))

(defn- get-catch-up
  [state]
  (get-in state [:persistence :catch-up]))

(defn- drop-catch-up
  [state]
  (update state :persistence dissoc :catch-up))

(defn- settle-save-catch-up
  [state file-id load-id entry-id through]
  (let [demand (get-catch-up state)
        owns-read (= entry-id (:entry-id demand))]
    (if (and (= file-id (:file-id demand))
             (= load-id (:load-id demand))
             (or owns-read (and (nil? (:entry-id demand)) (nil? (:token demand)))))
      (let [demand (cond-> (dissoc demand :token :entry-id :in-flight-reconnect)
                     ;; WebSocket canceled the read before it could check the reconnect.
                     (:in-flight-reconnect demand) (assoc :reconnected true))]
        (if (or (:reconnected demand) (:force-reload demand) (> (:minimum demand) through))
          (assoc-in state [:persistence :catch-up] demand)
          (drop-catch-up state)))
      state)))

(defn- reconciliation-params
  [file-id features]
  (with-meta {:id file-id :features features} {::rp/cache "no-store"}))

(defn- get-reconciliation-file
  [file-id features {:keys [library-consumer linked-library-read]}]
  (let [[cmd params resolve] (if linked-library-read
                               [:get-linked-library
                                {:file-id library-consumer :library-id file-id :features features}
                                (partial fpmap/resolve-linked-library library-consumer)]
                               [:get-file (reconciliation-params file-id features) fpmap/resolve-file])]
    (->> (rx/defer #(rp/cmd! cmd params))
         (rx/mapcat (fn [file]
                      ;; The resolver substitutes an empty map for missing data.
                      (if (and library-consumer (not (map? (:data file))))
                        (rx/of nil)
                        (resolve file)))))))

(defn- reconcile-file
  "Reads the server state without resending a confirmed save. The read
  stays scoped to its file, version, and workspace opening."
  [file-id {:keys [entry-id retry initial-file completed-save library-link-id
                   restore load-id restore-retried token rebase-scope] :as options}]
  (let [started (volatile! nil)
        retired (volatile! nil)
        detached (volatile! nil)]
    (ptk/reify ::reconcile-file
      IDeref
      (-deref [_] @retired)

      ptk/UpdateEvent
      (update [_ state]
        (let [{:keys [vern latest]} (get-file-order state file-id)
              file          (get-live-file state file-id)
              known         (get-reconciliation state file-id)
              relinked      (when (and (nil? token)
                                       (some? (:library-of file))
                                       (= (:current-file-id state) (:library-of file))
                                       (library-reconciliation? known)
                                       (not (library-save-reconciliation? known))
                                       (not (library-link-current? state file-id known)))
                              known)
              known         (when-not relinked known)
              rebase        (get-rebase-recovery state file-id)
              library-restore (get-library-restore state file-id)
              head          (get-save-head state file-id)
              library-save? (library-save-reconciliation? known)
              waiting       (waiting-save state file-id)
              answer        (:answer (::save-result waiting))
              repair        (get-save-repair answer)
              entry-id      (if library-save?
                              (:entry-id known)
                              (or entry-id (:entry-id known) (:id waiting)))
              demand        (get-catch-up state)
              transfer      (and (= file-id (:file-id demand))
                                 (= (:workspace-load-id state) (:load-id demand)))]
          (cond
            (or (and load-id (not= load-id (:workspace-load-id state)))
                (and rebase-scope (not= rebase-scope (get-rebase-scope rebase)))
                (and (or (contains? options :library-link-confirmation-id)
                         (contains? options :library-load-order))
                     (not (library-link-current? state file-id options)))
                (and (nil? token) (some? library-link-id) (not= library-link-id (:library-link-id file)))
                (and token
                     (not (and (library-reconciliation? known) (not (:loading known))
                               (reconciliation-request-current? state file-id options)
                               (= library-link-id (:library-link-id known)))))
                (and restore (or (not= file-id (:current-file-id state))
                                 (if-let [revn (:revn restore)]
                                   (<= revn latest)
                                   (= vern (:vern restore))))))
            state

            (and library-save? (not (owns-library-reconciliation? state file-id known)))
            state

            (and library-restore (nil? entry-id) (not completed-save)
                 (contains? @active-requests (::request-id head)))
            state

            (and (nil? entry-id) (not library-restore)
                 (= vern (:file-vern head)) (::request-id head)
                 (not (::acknowledged head))
                 (not (admission-rejected? head)))
            ;; A read could already include this POST. Keep the demand separate
            ;; from a running reconciliation so a failed attempt can still retry.
            (defer-rebase-recovery state file-id options)

            (and (library-reconciliation? known)
                 (not (library-link-current? state file-id known))
                 (not (and library-save? (= (:library-consumer known) (:library-of file)))))
            (if retry
              (do (vreset! detached {:entry-id entry-id})
                  (finish-reconciliation state file-id))
              state)

            (or (some? (:data file)) library-restore
                (and library-save? (= (:library-consumer known) (:library-of file))))
            (let [pstate      (:persistence state)
                  start?      (or (nil? known) (and retry (not (:loading known))))
                  consumer    (when (= (:current-file-id state) (:library-of file)) (:library-of file))
                  save-vern   (if library-save? (:vern known) (get-in pstate [:index entry-id :file-vern]))
                  replacement (or library-restore
                                  (and consumer entry-id (or (:library-version-changed known) (not= save-vern vern))))
                  ;; Leave edits on the new library base alone until a read proves it.
                  demand      (cond-> (-> (merge-read-demand known rebase)
                                          (merge-read-demand options)
                                          (update :minimum max (or (porder/get-saved-revn answer) (:revn answer) 0)
                                                  (:minimum library-restore 0) latest))
                                transfer (update :minimum max (:minimum (get-catch-up state) 0))
                                repair (update :repairs (fnil conj #{}) repair))
                  restore-only (and (:restore demand) (nil? entry-id)
                                    (empty? (:repairs demand)) (nil? (:rollback-targets demand)))
                  trimmed     (if (or replacement restore-only)
                                pstate
                                (pcm/without-unsent-compensations pstate file-id vern (complement ::request-id)))
                  inventory   (when (and start? consumer)
                                (::library-inventory options))
                  linked-read (when-let [{:keys [before after]} inventory]
                                (some? (:deleted-at (reconcile-inventory-metadata file before after))))
                  request     (cond-> (assoc demand
                                             :entry-id entry-id
                                             :compensation-skipped (or (:compensation-skipped known)
                                                                       (not= pstate trimmed)))
                                (or transfer entry-id
                                    (and (catch-up-enabled?) (= file-id (:current-file-id state))))
                                (assoc :check-restore true)
                                restore-retried (assoc :restore-retried true)
                                start? (assoc :token (uuid/next)
                                              :load-id (:workspace-load-id state)
                                              :vern vern
                                              :library-consumer consumer
                                              :library-link-id (:library-link-id file)
                                              :loading true)
                                (and consumer entry-id) (assoc :vern save-vern)
                                (and consumer entry-id start?) (assoc :read-vern vern)
                                ;; A confirmed POST can transfer, but the recovery read's scope cannot.
                                (and start? library-save?
                                     (not (library-link-current? state file-id known)))
                                (dissoc :library-link-confirmation-id :linked-library-read ::library-inventory)
                                inventory (merge (assoc (select-keys options [:library-link-confirmation-id])
                                                        ::library-inventory inventory
                                                        :linked-library-read linked-read))
                                replacement (assoc :library-version-changed true))]
              (when start? (vreset! started request))
              (when transfer (vreset! retired file-id))
              (-> state
                  (assoc :persistence trimmed)
                  (cond-> transfer drop-catch-up)
                  (update :persistence d/update-in-when [:rebase-recoveries] dissoc file-id)
                  (mark-confirmed entry-id)
                  (cond-> (not (or replacement restore-only))
                    (update :persistence pcm/mark-undo-uncertain file-id vern))
                  (assoc-in [:persistence :reconciliations file-id] request)))
            :else
            (-> state
                (protect-unsettled-undo (get-in state [:persistence :index entry-id]))
                (mark-confirmed entry-id)))))

      ptk/WatchEvent
      (watch [_ state stream]
        (if-let [request @started]
          (let [features  (features/get-enabled-features state (:current-team-id state))
                inventory (when-let [inventory (::library-inventory request)]
                            ;; Only the covering GET supplies the mark. Protect changes since it started.
                            (assoc-in inventory [:before :deleted-at] (:deleted-at (get-live-file state file-id))))]
            (->> (if (and initial-file
                          (covers-library-restore? (get-library-restore state file-id) initial-file)
                          (>= (:revn initial-file) (:minimum request)))
                   (rx/of initial-file)
                   (->> (get-reconciliation-file file-id features request)
                        (rx/map (fn [file]
                                  (cond-> file
                                    (and file inventory)
                                    (vary-meta assoc ::library-inventory
                                               (assoc-in inventory [:after :deleted-at] (:deleted-at file))))))))
                 (rx/map (fn [file]
                           (cond-> file
                             (catch-up-enabled?) (vary-meta assoc ::fresh-file-read true))))
                 (rx/if-empty nil)
                 (rx/take 1)
                 (rx/map #(reconciliation-result file-id request %))
                 (rx/catch
                  (fn [cause]
                    (let [data (ex-data cause)]
                      (cond
                        (transient-error? data)
                        (rx/of (reconciliation-result file-id request nil))

                        (library-reconciliation? request)
                        (rx/of (reconciliation-result file-id
                                                      (assoc request :terminal-library-error (some? (:type data)))
                                                      nil))

                        (contains? #{:not-found :internal} (:type data))
                        (rx/of (abandon-reconciliation file-id true cause))

                        :else
                        (rx/of (abandon-reconciliation file-id false cause))))))
                 (rx/take-until (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                                                (ptk/type? ::dw/initialize-workspace %))
                                           stream))))
          (cond
            @detached
            (settle-detached-library state file-id (:entry-id @detached))

            (and entry-id (or (nil? load-id) (= load-id (:workspace-load-id state)))
                 (not (library-save-reconciliation? (get-reconciliation state file-id)))
                 (nil? (:data (get-live-file state file-id))))
            (rx/of (commit-persisted {:id entry-id :file-id file-id}))

            :else (rx/empty)))))))

(defn reconcile-restored-file
  "Joins an in-flight recovery read when a restore notice arrives."
  [{:keys [file-id revn vern] :as details}]
  (reconcile-file file-id
                  (cond-> {:check-restore true :restore details :retry true}
                    (some? revn) (assoc :minimum revn :restore-minimum {vern revn}))))

(defn reconcile-restored-library
  "Refresh a linked library after a restore without crossing the POST's base."
  [{:keys [file-id revn vern]}]
  (ptk/reify ::reconcile-restored-library
    ptk/UpdateEvent
    (update [_ state]
      (let [consumer-id (:current-file-id state)
            load-id     (:workspace-load-id state)
            file        (get-live-file state file-id)
            prior       (get-library-restore state file-id)
            order       (get-file-order state file-id)
            observed    (:minimum (get-library-observation state file-id) 0)
            floor       (max revn observed)]
        (if (and (some? consumer-id) (some? load-id)
                 (not= file-id consumer-id)
                 (= consumer-id (:library-of file))
                 (> revn (:revn prior -1))
                 ;; Only a full read proves the version of a library.
                 ;; A legacy delta can advance :latest without carrying vern.
                 (not (and (:data file)
                           (>= (:covered order) floor)
                           (or (> (:covered order) revn) (= vern (:vern order))))))
          (-> state
              (update-in [:files file-id] dissoc ::restored-library-at)
              (assoc-in [:persistence :library-restores file-id]
                        {:library-consumer consumer-id :load-id load-id
                         :library-link-id (:library-link-id file) :vern vern :revn revn
                         :noticed-at (ct/now)
                         :minimum (max floor (:minimum prior 0) (if (:data file) (:latest order) 0))
                         :previous-vern (when (and (:data file) (not= vern (:vern order))) (:vern order))}))
          state)))
    ptk/WatchEvent
    (watch [_ state _]
      (let [demand (get-library-restore state file-id)]
        (when (and (= revn (:revn demand)) (= vern (:vern demand))
                   (:data (get-live-file state file-id)))
          (if-let [entry (waiting-save state file-id)]
            (rx/of (settle-opt-in (:id entry)))
            (rx/of (reconcile-file file-id (assoc (select-keys demand [:load-id :library-link-id])
                                                  :retry true)))))))))

(defn- reconcile-library-load
  [state stream scope id inventory initial-file]
  (let [head    (get-save-head state id)
        options (assoc (dissoc scope :link-result) :retry true ::library-inventory inventory)]
    (if (and (nil? (:data (get-live-file state id)))
             (contains? @active-requests (::request-id head)))
      ;; Only this load knows which route the initial GET authorized. A
      ;; failed POST stays queued, so resume after classification instead.
      (->> stream
           (rx/filter #(and (or (ptk/type? ::discard-commit %)
                                (ptk/type? ::library-save-failed %))
                            (= (:id head) @%)))
           (rx/take 1)
           (rx/take-until (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                                          (ptk/type? ::dw/initialize-workspace %)) stream))
           (rx/take-until (or (:link-result scope) (rx/empty)))
           (rx/map #(reconcile-file id (assoc options :completed-save (ptk/type? ::library-save-failed %)))))
      (rx/of (reconcile-file id (assoc options :initial-file initial-file))))))

(defn resume-unloaded-library-restore
  "A failed load can leave a link with a restore notice but no read to release the save."
  [scope id & [inventory]]
  (ptk/reify ::resume-unloaded-library-restore
    ptk/WatchEvent
    (watch [_ state stream]
      (let [file (get-live-file state id)]
        (when (and (library-link-current? state id scope)
                   (nil? (:data file))
                   (get-library-restore state id)
                   (not (:loading (get-reconciliation state id))))
          ;; The link result belongs to the failed load, not this recovery.
          (reconcile-library-load state stream (dissoc scope :link-result) id
                                  (or inventory {:before file :after file}) nil))))))

(defn linked-library-loaded
  "Install a library loaded for this opening, or settle its restore demand."
  [scope {:keys [id revn] :as file}]
  (let [current? #(library-link-current? % id scope)]
    (ptk/reify ::linked-library-loaded
      ptk/UpdateEvent
      (update [_ state]
        (let [previous (get-live-file state id)]
          (if (and (current? state) (nil? (get-library-restore state id)))
            (cond
              (or (nil? (:data previous)) (> (or revn 0) (:revn previous 0)))
              (-> state
                  (assoc-in [:files id] (merge file (get-linked-library-metadata state file)))
                  (file-base-loaded file))

              (and (= revn (:revn previous)) (= (:vern file) (:vern previous)))
              (if-let [metadata (get-refreshed-library-metadata previous file)]
                (update-in state (get-live-file-path state id) merge metadata)
                state)

              :else state)
            state)))
      ptk/WatchEvent
      (watch [_ state stream]
        (let [result (:link-result scope)
              loaded (get-live-file state id)]
          (if (and (current? state) (get-library-restore state id))
            (rx/merge
             (when result
               (->> stream
                    (rx/filter (ptk/type? ::reconciliation-result))
                    (rx/map deref)
                    (rx/filter #(and (= id (:file-id %))
                                     (= (:load-id scope) (:load-id %))
                                     (= (:library-link-id scope) (:link-id %))))
                    (rx/take 1)
                    (rx/take-until result)
                    (rx/tap #(rx/push! result (:installed %)))
                    (rx/ignore)))
             (reconcile-library-load state stream scope id (::library-inventory (meta file)) file))
            (when result
              (rx/push! result (and (current? state) (some? (:data loaded))
                                    (= (:vern file) (:vern loaded))))
              (rx/empty))))))))

(defn- catch-up-current?
  [state {:keys [file-id load-id vern base-id] :as request}]
  (let [order (get-file-order state file-id)]
    (and (= file-id (:current-file-id state))
         (= load-id (:workspace-load-id state))
         (= vern (:vern order))
         (= base-id (:base-id order))
         (= (:token request) (:token (get-catch-up state)))
         (not (previewing-file? state file-id))
         (not (get-reconciliation state file-id)))))

(defn- catch-up-save-answer?
  [{:keys [recovery written repair rejected media-relinked]}]
  (and (= :catch-up (:mode recovery))
       (= [:edit] (mapv :kind written))
       (not (or repair rejected media-relinked))))

(defn- get-waiting-range
  [state file-id entry-id]
  (when-let [entry (waiting-save state file-id)]
    (let [{:keys [answer sent-revn request-id] :as save} (::save-result entry)
          order (get-file-order state file-id)]
      (when (and (catch-up-enabled?)
                 (catch-up-save-answer? answer)
                 (save-attempt-current? state entry-id request-id)
                 (save-base-current? state save order)
                 (not (::uncertain entry)))
        (when-let [revisions (porder/save-revisions sent-revn answer)]
          (when (= :wait (porder/save-decision order revisions))
            (assoc revisions :request-id request-id)))))))

(defn- apply-catch-up-result
  [{:keys [file-id load-id vern since until own entry-id required request-id] :as request} response]
  (let [result (volatile! nil)
        accepted (volatile! nil)]
    (dch/rebase-commits
     file-id
     {:prepare
      (fn [state]
        (when (catch-up-current? state request)
          (let [demand  (get-catch-up state)
                order   (get-file-order state file-id)
                rows    (porder/get-catch-up-rows order since until response)
                pending (pcm/pending-commits (:persistence state) file-id vern)
                data    (:data (get-live-file state file-id))
                entry   (when entry-id (waiting-save state file-id))
                save    (::save-result entry)
                own-ok? (or (nil? entry-id)
                            (and (some? rows)
                                 (= request-id (:request-id save))
                                 (save-attempt-current? state entry-id request-id)
                                 (save-base-current? state save order)
                                 (catch-up-save-answer? (:answer save))
                                 (<= (:revn own) (:head response))
                                 (= own (:confirmed-row response))
                                 (not= :reconcile (porder/save-decision order {:target until :required required}))
                                 (every? (fn [{:keys [id revn]}] (= id (get required revn)))
                                         (:rows response))))
                history (get-in state [:persistence :remote-changes file-id])
                steps   (mapv :changes rows)
                changes (into [] cat steps)]
            (vreset! result :reload)
            (when (and (some? rows) own-ok? (not (:force-reload demand))
                       (or until (>= (:through response) (:minimum request 0)))
                       ;; The pending head stays optimistic until the rebase
                       ;; succeeds. Its local redo is not a remote row.
                       (replay/safe-pending? data pending changes history (:base-id order)))
              (vreset! result :install)
              (vreset! accepted rows)
              (let [pending (when-not (replay/separate-pages? pending changes) pending)]
                {:undo pending :remote-steps steps :redo pending :separate-steps true
                 :on-applied
                 (fn [state]
                   (let [order (assoc order :incremental-base true)
                         state (assoc-in state [:persistence :file-order file-id] order)
                         state (reduce (fn [state {:keys [id] :as row}]
                                         (record-applied-message state
                                                                 (assoc row :file-id file-id :vern vern
                                                                        :revision-ids [id] :catch-up-verified true)))
                                       state rows)
                         demand (dissoc demand :token :entry-id :in-flight-reconnect)]
                     (if entry-id
                       (-> state
                           (assoc-in [:persistence :catch-up]
                                     (update demand :minimum max (:head response)))
                           (assoc-in [:persistence :index entry-id ::verified-edit] own))
                       (if (or (:reconnected demand) (> (:minimum demand) (:through response)))
                         (assoc-in state [:persistence :catch-up] demand)
                         (drop-catch-up state)))))})))))
      :after
      (fn [state outcome]
        (cond
          (or (= :reload @result) (= :failed outcome))
          (rx/of (reconcile-file file-id
                                 (cond-> {:check-restore true :entry-id entry-id :load-id load-id}
                                   (and (= vern (:vern response)) (int? (:head response)))
                                   (assoc :minimum (:head response)))))

          (= :applied outcome)
          (rx/concat
           (rx/map #(remote-changes-applied file-id %) (rx/from @accepted))
           (cond
             entry-id (rx/of (settle-opt-in entry-id))
             (get-catch-up state) (rx/of (request-catch-up file-id load-id {}))
             :else (rx/empty)))

          :else (rx/empty)))})))

(defn request-catch-up
  "Collects recovery demands for the current opening and owns one read at a time."
  [file-id load-id {:keys [minimum reconnected force-reload entry-id]}]
  (let [action (volatile! nil)]
    (ptk/reify ::request-catch-up
      ptk/UpdateEvent
      (update [_ state]
        (if (and (some? load-id)
                 (= load-id (:workspace-load-id state))
                 (= file-id (:current-file-id state))
                 (some? (:data (get-live-file state file-id))))
          (let [order   (get-file-order state file-id)
                prior   (get-catch-up state)
                prior   (when (and (= file-id (:file-id prior)) (= load-id (:load-id prior))) prior)
                demand  (cond-> (assoc prior :file-id file-id :load-id load-id
                                       :minimum (max (or minimum 0) (:minimum prior 0)))
                          reconnected (assoc :reconnected true)
                          force-reload (assoc :force-reload true)
                          entry-id (assoc :entry-id entry-id))
                head    (get-in state [:persistence :index (peek (get-in state [:persistence :queue]))])
                own-save (= file-id (:file-id head))
                settle-id (:entry-id demand)
                range   (when settle-id (get-waiting-range state file-id settle-id))
                state   (assoc-in state [:persistence :catch-up] demand)]
            (cond
              (:token demand) state

              (and own-save
                   (or (contains? @active-requests (::request-id head))
                       (and (nil? settle-id) (or (::save-result head) (:confirmed head) (::uncertain head)))))
              state

              (or (get-reconciliation state file-id)
                  (:force-reload demand)
                  (not (:incremental-base order))
                  (not (porder/proven-base? order (:latest order)))
                  (previewing-file? state file-id)
                  (and settle-id (nil? range)))
              (do (vreset! action :reload) state)

              (and (not settle-id) (not (:reconnected demand))
                   (<= (:minimum demand) (:through order)))
              (drop-catch-up state)

              :else
              (let [token (uuid/next)
                    request (cond-> (assoc demand :token token :vern (:vern order)
                                           :since (:through order) :base-id (:base-id order))
                              range (assoc :until (:target range)
                                           :own (:own range)
                                           :required (:required range)
                                           :request-id (:request-id range)))]
                (vreset! action request)
                (assoc-in state [:persistence :catch-up]
                          (assoc demand :token token :reconnected false
                                 :in-flight-reconnect (:reconnected demand))))))
          state))

      ptk/WatchEvent
      (watch [_ _ stream]
        (let [{:keys [vern since until own entry-id] :as request} @action]
          (cond
            (= :reload @action) (rx/of (reconcile-file file-id {:check-restore true :load-id load-id}))
            request
            (let [params (cond-> {:file-id file-id :vern vern :since since}
                           until (assoc :until until)
                           own (assoc :confirm-id (:id own)))]
              (->> (rx/defer #(rp/cmd! :get-file-changes params))
                   (rx/timeout unseen-changes-timeout-ms (rx/of nil))
                   (rx/if-empty nil)
                   (rx/take 1)
                   (rx/map #(apply-catch-up-result request %))
                   (rx/catch
                    (fn [cause]
                      (let [data (ex-data cause)]
                        (if (transient-error? data)
                          (rx/of (apply-catch-up-result request nil))
                          (rx/of (abandon-reconciliation
                                  file-id
                                  (contains? #{:not-found :internal} (:type data))
                                  cause))))))
                   (rx/take-until
                    (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                                    (ptk/type? ::dw/initialize-workspace %)
                                    (ptk/type? :app.main.data.workspace.versions/enter-preview %)
                                    (and entry-id (ptk/type? ::commit-persisted %) (= entry-id (:id @%)))
                                    (and (ptk/type? ::dw/bundle-fetched %) (= file-id (:file-id @%)))
                                    (and (or (ptk/type? ::persist-commit %)
                                             (ptk/type? ::reconcile-file %))
                                         (= file-id @%)))
                               stream))))
            :else (rx/empty)))))))

(defn- wait-for-save-predecessors
  [entry-id stream]
  (->> (rx/timer unseen-changes-timeout-ms)
       (rx/take-until
        (rx/filter #(or (and (ptk/type? ::commit-persisted %) (= entry-id (:id @%)))
                        (ptk/type? ::dw/finalize-workspace %)
                        (ptk/type? ::dw/initialize-workspace %))
                   stream))
       (rx/map (fn [_] (settle-opt-in entry-id :timeout)))))

(defn- save-decision
  [state {:keys [file-id] :as entry} {:keys [answer] :as save} revisions order]
  (if (or (not (save-base-current? state save order))
          (get-reconciliation state file-id)
          (get-rebase-recovery state file-id)
          (get-library-restore state file-id)
          (previewing-file? state file-id)
          (:media-relinked answer)
          (::uncertain entry)
          (nil? revisions))
    :reconcile
    (let [action (porder/save-decision order revisions)]
      (if (and (= :wait action)
               (or (:rejected answer) (= :reload (get-in answer [:recovery :mode]))))
        :reconcile
        action))))

(defn- unsafe-repair-undo?
  [commit]
  (or (:undo-uncertain commit)
      (:compensation commit)
      (empty? (:undo-changes commit))))

(defn- settle-opt-in
  ([entry-id] (settle-opt-in entry-id :observe))
  ([entry-id phase]
   (ptk/reify ::settle-opt-in
     ptk/WatchEvent
     (watch [_ state stream]
       (let [{:keys [file-id file-vern] :as entry} (get-in state [:persistence :index entry-id])
             {:keys [answer request-id sent-revn load-id] :as save} (::save-result entry)
             {:keys [revn repair]} answer
             saved-revn (porder/get-saved-revn answer)
             repairs    (when-let [row (get-save-repair answer)] #{row})
             minimum    (or saved-revn revn)
             reconcile  #(reconcile-file file-id {:minimum minimum :entry-id entry-id :repairs repairs})]
         (cond
           (or (nil? answer) (::rollback-pending entry)
               (not (save-attempt-current? state entry-id request-id)))
           (rx/empty)

           (or (stale-commit? state entry) (nil? (:data (get-live-file state file-id))))
           (rx/of (commit-persisted entry true))

           (nil? saved-revn)
           (let [revisions (porder/rejected-base sent-revn answer)
                 order     (get-file-order state file-id)]
             (rx/of (if (= :apply (save-decision state entry save revisions order))
                      (commit-persisted entry)
                      (reconcile))))

           :else
           (let [decision  (volatile! :ignore)
                 revisions (porder/save-revisions sent-revn answer)]
             (rx/of
              (dch/rebase-commits
               file-id
               {:prepare
                (fn [state]
                  (let [live (get-in state [:persistence :index entry-id])]
                    (when (and (= save (::save-result live))
                               (save-attempt-current? state entry-id request-id)
                               (not (::rollback-pending live))
                               (not (stale-commit? state live)))
                      (let [order  (get-file-order state file-id)
                            action (save-decision state live save revisions order)]
                        (vreset! decision action)
                        (when (= :apply action)
                          (let [pending (when repair
                                          ;; A before-edit repair needs the accepted head too.
                                          ;; Read it from the live queue after rejection rollback.
                                          (let [source (if (= :before-edit (:position repair))
                                                         state
                                                         (mark-confirmed state entry-id))]
                                            (pcm/pending-commits (:persistence source) file-id file-vern)))
                                message (cond-> {:revn saved-revn
                                                 :revision-ids (:revision-ids revisions)
                                                 :catch-up-verified (= (::verified-edit live) (:own revisions))}
                                          (:repair-base-revn revisions)
                                          (assoc :repair-base-revn (:repair-base-revn revisions)))]
                            (if (some unsafe-repair-undo? pending)
                              (do (vreset! decision :reconcile) nil)
                              {:undo pending :remote (:changes repair) :redo pending
                               :separate-steps true
                               :on-applied
                               (fn [state]
                                 (let [applied (porder/applied order message)]
                                   (cond-> (-> state
                                               (mark-confirmed entry-id)
                                               (assoc-in [:persistence :file-order file-id] applied)
                                               (dsh/update-file file-id #(assoc % :revn saved-revn))
                                               (settle-save-catch-up file-id load-id entry-id (:through applied)))
                                     repair (update :persistence remember-remote-changes
                                                    file-id saved-revn (:changes repair))
                                     repair (update :persistence pcm/mark-undo-uncertain file-id file-vern))))})))))))
                :after
                (fn [state outcome]
                  (cond
                    (= :applied outcome)
                    (rx/concat
                     (if repairs
                       (let [scope {:file-id file-id :load-id load-id :vern file-vern}]
                         (if (:rejected answer)
                           (notify-save-repairs scope repairs)
                           (rx/of (notify-file-repairs scope repairs false))))
                       (rx/empty))
                     (rx/of (commit-persisted entry)))

                    (or (= :failed outcome) (= :reconcile @decision))
                    (rx/of (reconcile))

                    (= :wait @decision)
                    (case phase
                      :initial (wait-for-save-predecessors entry-id stream)
                      :timeout (rx/of (if (and (= file-id (:current-file-id state))
                                               (get-waiting-range state file-id entry-id))
                                        (request-catch-up file-id load-id {:minimum minimum :entry-id entry-id})
                                        (reconcile)))
                      (rx/empty))

                    :else (rx/empty)))})))))))))

(defn- begin-opt-in-settlement
  [id {:keys [request-id] :as result}]
  (ptk/reify ::begin-opt-in-settlement
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (save-attempt-current? state id request-id)
        (update-in [:persistence :index id]
                   #(cond-> (dissoc % ::rollback-pending)
                      (not (:confirmed %)) (assoc ::save-result result)))))

    ptk/WatchEvent
    (watch [_ state _]
      (if (save-attempt-current? state id request-id)
        (rx/of (settle-opt-in id :initial))
        (rx/empty)))))

(defn- abandon-view-reconciliations
  "An opening owns its reads, not its edits. Confirmed writes are not
  replayed when the next opening reads the file from the server."
  []
  (let [settled (volatile! nil)]
    (ptk/reify ::abandon-view-reconciliations
      ptk/UpdateEvent
      (update [_ state]
        (let [{:keys [queue index]} (:persistence state)
              entry (get index (peek queue))]
          (when (or (::save-result entry) (:confirmed entry))
            (vreset! settled entry))
          (-> state
              (protect-unsettled-undo @settled)
              (mark-confirmed (:id @settled))
              (update :persistence dissoc :file-order :reconciliations :rebase-recoveries :library-restores
                      :preview-effects :catch-up))))

      ptk/WatchEvent
      (watch [_ _ _]
        (if-let [entry @settled]
          (rx/of (commit-persisted entry))
          (rx/empty))))))

(defn- discard-commit
  ([commit-id] (discard-commit commit-id nil))
  ([commit-id ready?]
   (let [discarded (volatile! nil)]
     (ptk/reify ::discard-commit
       IDeref
       (-deref [_] (when @discarded commit-id))

       ptk/UpdateEvent
       (update [_ state]
         (if (or (nil? ready?) (ready? state))
           (let [release-error? (and ready?
                                     (= :error (get-in state [:persistence :status]))
                                     (= commit-id (get-in state [:persistence :error :commit-id])))]
             (vreset! discarded (if release-error? :released-error :discarded))
             (update state :persistence (fn [pstate]
                                          (-> pstate
                                              (update :queue (fn [queue]
                                                               (if (= commit-id (peek queue))
                                                                 (pop queue)
                                                                 (throw (ex-info "invalid state" {})))))
                                              (update :index dissoc commit-id)
                                              (pcm/keep-saved-commits (get-in pstate [:index commit-id]))
                                              (pcm/prune-remote-changes (get-in pstate [:index commit-id :file-id]))
                                              (d/update-when :rebase-recoveries dissoc (get-in pstate [:index commit-id :file-id]))
                                              (assoc :last-progress-at (inst-ms (ct/now)))
                                              (cond-> (or release-error? (= :retrying (:status pstate)))
                                                (assoc :status :saving)

                                                release-error?
                                                (dissoc :error))
                                              (dissoc :stall-reported :failing-since :recovering
                                                      :slow-failures :attempts :retry-token
                                                      :retry-for :retry-after-read)))))
           state))

       ptk/WatchEvent
       (watch [_ _ _]
         (when (and ready? @discarded)
           (if (= :released-error @discarded)
             (rx/of (ntf/hide :tag errors/persistence-failed-tag) (resume-persistence))
             (rx/of (run-persistence-task)))))))))

(defn- without-commits
  "`buffer` without `commits`."
  [buffer commits]
  (let [ids (into #{} (map :id) commits)]
    (into [] (remove #(contains? ids (:id %))) buffer)))

(defn- persistable-commit?
  [commit]
  (or (not (contains? commit :redo-changes))
      (seq (:redo-changes commit))))

(defn- buffer-commit
  "Keeps a local commit in the buffer until the next flush."
  [commit]
  (ptk/reify ::buffer-commit
    ptk/UpdateEvent
    (update [_ state]
      (if (persistable-commit? commit)
        (let [number (get-in state [:persistence :remote-seq] 0)]
          (update-in state [:persistence :buffer] (fnil conj [])
                     (cond-> (assoc commit :remote-seq number)
                       (contains? (:tags commit) ::compensation)
                       (assoc :compensation true))))
        state))))

(defn- append-commit
  "Event used internally to append the current change to the
  persistence queue."
  [{:keys [id] :as commit}]
  (let [run-id (uuid/next)]
    (ptk/reify ::append-commit
      ptk/UpdateEvent
      (update [_ state]
        (log/trc :hint "append-commit" :method "update" :commit-id (dm/str id))
        (update state :persistence
                (fn [pstate]
                  (-> pstate
                      (cond-> (not= :error (:status pstate))
                        (update :run-id d/nilv run-id))
                      (update :buffer without-commits (:commits commit))
                      (update :queue queue-conj id)
                      (update :index assoc id commit)))))

      ptk/WatchEvent
      (watch [_ state _]
        (let [pstate (:persistence state)]
          ;; A `:retrying` episode keeps its run id, so a new edit only
          ;; joins the queue: the live runner sends it after the head, and
          ;; resends stay on the backoff schedule and its attempt budget.
          (when (and (not= :error (:status pstate))
                     (= run-id (:run-id pstate)))
            (rx/of (update-status :saving)
                   (run-persistence-task))))))))

(defn- drop-file-commits
  "Removes every queued commit belonging to `file-id`, together with its
  index entry."
  [pstate file-id]
  (if-not file-id
    pstate
    (let [dropped (into #{}
                        (keep (fn [commit-id]
                                (when (= file-id (get-in pstate [:index commit-id :file-id]))
                                  commit-id)))
                        (:queue pstate))]
      (if (empty? dropped)
        pstate
        (-> pstate
            (update :queue #(into (empty %) (remove dropped) %))
            (update :index #(apply dissoc % dropped)))))))

(defn- notify-failure?
  "False for a failed attempt of the slow cycle: it repeats a failure the
  user was already told about."
  [pstate]
  (not (and (:recovering pstate)
            (slow-retry-pending? pstate))))

(defn- error-codes
  "Sorted distinct codes of the validation details of `error`, or nil."
  [{:keys [details]}]
  (some->> (seq details) (keep :code) distinct sort vec not-empty))

(defn- save-failed-event
  "Audit event for a save failure the user is told about, so failed saves
  can be counted and split by file and by validation code. `props` adds
  the fields of each kind of failure."
  [error file-id props]
  (ev/event (assoc props
                   ::ev/name "save-failed"
                   :code (:code error)
                   :file-id file-id
                   :error-codes (error-codes error))))

(defn- queue-failed-event
  "`save-failed` event of a queue halted by `error` in `pstate`."
  [{:keys [error queue index] :as pstate}]
  (save-failed-event error
                     (or (dm/get-in index [(:commit-id error) :file-id])
                         (:file-id error))
                     {:cause-type (:cause-type error)
                      :retrying (slow-retry-pending? pstate)
                      :queued-commits (count queue)}))

(defn- rejected-event
  "`save-failed` event of the commits of `file-id` that the server
  `rejected`: they are undone, so they count as a failed save."
  [state file-id {:keys [error commit-ids]}]
  (save-failed-event error file-id
                     {:cause-type (:type error)
                      :retrying false
                      :rejected-commits (count commit-ids)
                      :queued-commits (count (dm/get-in state [:persistence :queue]))}))

(defn- end-stopped-slow-cycle
  "Clears `:recovering` when the slow cycle no longer resends the failure:
  the limit of slow failures is reached or the retry window closed."
  [pstate]
  (cond-> pstate
    (not (slow-retry-pending? pstate))
    (dissoc :recovering)))

(defn- persistence-failed
  [commit-id cause]
  (ptk/reify ::persistence-failed
    ptk/UpdateEvent
    (update [_ state]
      (let [data (ex-data cause)]
        (update state :persistence
                (fn [pstate]
                  (-> pstate
                      (assoc :status :error
                             :error (assoc data
                                           :type :persistence
                                           :code (:code data :save-failed)
                                           :cause-type (:type data)
                                           :commit-id commit-id
                                           :hint (ex-message cause)
                                           ::errors/handled? true))
                      (update :failing-since d/nilv (inst-ms (ct/now)))
                      (dissoc :run-id :last-progress-at :stall-reported
                              :attempts :retry-token :retry-for :retry-after-read)
                      (end-stopped-slow-cycle))))))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [pstate (:persistence state)]
        (rx/merge
         ;; The terminal toast replaces the reconnect notice, hidden by tag.
         (rx/of (ptk/data-event ::error cause)
                (ntf/hide :tag reconnecting-tag))
         (if (notify-failure? pstate)
           (rx/of (queue-failed-event pstate))
           (rx/empty))
         ;; A transport failure that outlasts the backoff can still pass, so
         ;; the queue keeps trying at a slow pace.
         (if (and (not (:suspended pstate))
                  (slow-retry-pending? pstate))
           (slow-retry-cycle stream)
           (rx/empty)))))

    ptk/EffectEvent
    (effect [_ state _]
      ;; Notifies without the global handlers, which may reload the file or
      ;; navigate away and lose the retained changes.
      (let [pstate (:persistence state)]
        (when (notify-failure? pstate)
          (errors/flash-persistence cause
                                    :retrying (slow-retry-pending? pstate)
                                    :busy (busy-server-error? (ex-data cause))))))))

(defn- persistence-transient-failure
  "Transient save failure: the head commit stays queued and a retry is
  scheduled with backoff instead of parking the save in `:error`. Once the
  budget (`retry-delays-ms`) is exhausted, the commit has `max-slow-failures`
  slow failures, or the failed attempt was one of the slow cycle, the
  failure falls through to the `persistence-failed` path, which schedules
  the next slow attempt while `slow-retry-pending?`. While retries are suspended
  nothing is scheduled: the episode waits for a file to be opened again.
  `elapsed-ms` is how long the failed attempt took."
  [commit-id cause elapsed-ms]
  (ptk/reify ::persistence-transient-failure
    ptk/UpdateEvent
    (update [_ state]
      ;; Always counts (even past the budget): the watch routes on the
      ;; stored count, so it must read — never recompute — attempts.
      (let [attempts (inc (dm/get-in state [:persistence :attempts] 0))]
        (update state :persistence
                (fn [pstate]
                  (-> pstate
                      (assoc :status :retrying
                             :attempts attempts
                             :retry-token (uuid/next)
                             :retry-for commit-id
                             :last-progress-at (inst-ms (ct/now)))
                      (update :failing-since d/nilv (inst-ms (ct/now)))
                      (cond-> (>= elapsed-ms slow-failure-ms)
                        (update :slow-failures (fnil inc 0)))
                      (dissoc :stall-reported :retry-after-read))))))

    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [attempts recovering suspended slow-failures]} (:persistence state)]
        (cond
          (or recovering
              (> attempts (count retry-delays-ms))
              (>= (or slow-failures 0) max-slow-failures))
          (rx/of (persistence-failed commit-id cause))

          suspended
          (rx/empty)

          :else
          (rx/merge
           ;; One notice per episode: shown on the first attempt,
           ;; re-showing would only replace the identical toast.
           (when (= 1 attempts)
             (rx/of (ntf/show {:content (if (busy-server-error? (ex-data cause))
                                          (tr "errors.save-retrying-busy")
                                          (tr "errors.save-retrying"))
                               :type :toast
                               :level :warning
                               :tag reconnecting-tag})))
           (let [delay-ms (nth retry-delays-ms (dec attempts))
                 token    (dm/get-in state [:persistence :retry-token])]
             (->> (rx/timer delay-ms)
                  (rx/map (fn [_] (persist-commit commit-id {:token token})))))))))))

(defn- commit-persisted
  ([commit] (commit-persisted commit false))
  ([commit without-view?]
   (ptk/reify ::commit-persisted
     IDeref
     (-deref [_] commit)

     ptk/UpdateEvent
     (update [_ state]
       ;; Keep the acknowledgment even if the queue runner has stopped.
       (let [path [:persistence :index (:id commit)]]
         (cond-> state
           without-view? (-> (protect-unsettled-undo (get-in state path))
                             (mark-confirmed (:id commit)))
           :always (d/update-in-when path assoc ::acknowledged true)))))))

(defn- settle-replaced-head
  ([file-id] (settle-replaced-head file-id false))
  ([file-id restored?]
   (ptk/reify ::settle-replaced-head
     ptk/WatchEvent
     (watch [_ state _]
       (let [{:keys [queue index]} (:persistence state)
             entry (get index (peek queue))]
         (cond
           (and (:confirmed entry) (::acknowledged entry))
           (rx/of (commit-persisted entry))

           (and restored? (= file-id (:file-id entry)) (stale-commit? state entry)
                (not (contains? @active-requests (::request-id entry))))
           (if (and (admission-rejected? entry)
                    (not (or (:confirmed entry) (::save-result entry) (::acknowledged entry))))
             ;; A replacement read discards this rejected attempt; it never
             ;; acknowledges it. Recheck ownership before removing the head.
             (let [id (:id entry)
                   request-id (::request-id entry)]
               (rx/of (discard-commit id #(and (save-attempt-current? % id request-id)
                                               (stale-commit? % entry)))))
             (rx/of (run-persistence-task)))

           :else
           (if-let [retry (retry-after-file-read state file-id)]
             (rx/of retry)
             (rx/empty))))))))

(def rejected-tag
  "Tag of the notice that changes to the open file were rejected."
  :persistence-rejected)

(def ^:private other-file-rejected-tag
  "Tag of the notice that changes to a file not open were rejected."
  :persistence-rejected-other-file)

(def file-repaired-tag
  "Tag of the notice that the backend repaired the open file."
  :file-repaired)

(def repaired-rejected-tag
  "Tag of the notice that tells both of a repair and of rejected changes."
  :file-repaired-rejected)

(defn visible-rejection-or-repair?
  "True when `notification` is a visible notice of rejected changes or a repair."
  [{:keys [status tag]}]
  (and (= :visible status)
       (contains? #{rejected-tag other-file-rejected-tag kept-rejected-tag
                    file-repaired-tag repaired-rejected-tag}
                  tag)))

(def ^:private rejected-timeout-ms
  "How long the rejected changes notice stays; the report is sent anyway."
  10000)

(defn notify-repaired
  "Tells the user the backend repaired the open file. The store holds one
  toast, so a notice of rejected changes to that file still on screen is
  folded into it, keeping its report link."
  []
  (ptk/reify ::notify-repaired
    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [tag links]} (:notification state)]
        (rx/of
         (ntf/show
          (if (contains? #{rejected-tag repaired-rejected-tag kept-rejected-tag} tag)
            (cond-> {:content (if (= kept-rejected-tag tag)
                                (str (tr "workspace.notifications.file-repair-complete") " "
                                     (tr "errors.save-rejected-kept-saved-changes"))
                                (tr "workspace.notifications.file-repair-complete-changes-undone"))
                     :type :toast
                     :level :warning
                     :timeout nil
                     :tag (if (= kept-rejected-tag tag) tag repaired-rejected-tag)}
              (seq links)
              (assoc :links links))
            {:content (tr "workspace.notifications.file-repair-complete")
             :type :toast
             :level :info
             :timeout nil
             :tag file-repaired-tag})))))))

(defn- notify-file-repairs
  "Announces repairs independently of applying their changes."
  [{:keys [file-id load-id vern]} repairs covered-only?]
  (let [show? (volatile! false)]
    (ptk/reify ::notify-file-repairs
      ptk/UpdateEvent
      (update [_ state]
        (let [file  (get-live-file state file-id)
              order (get-file-order state file-id)]
          (if (and (= file-id (:current-file-id state))
                   (= load-id (:workspace-load-id state))
                   (= vern (:vern order))
                   (some? (:data file)))
            (let [unannounced (->> repairs
                                   (remove #(porder/announced-repair? order %))
                                   (filter #(or (not covered-only?)
                                                (porder/recovered-repair? order %))))]
              (if (seq unannounced)
                (do (vreset! show? true)
                    (assoc-in state [:persistence :file-order file-id]
                              (porder/announce-repairs order unannounced)))
                state))
            state)))

      ptk/WatchEvent
      (watch [_ _ _]
        (if @show?
          (rx/of (notify-repaired))
          (rx/empty))))))

(defn- rejection-notice
  "Text, tag and timeout of the notice that the changes `rejected` in a
  save of `file-id` were undone. A file other than the open one is named;
  a repair notice of the open file still on screen is folded into it."
  [state file-id {:keys [preexisting-damage]} {:keys [kept-saved]}]
  (let [file-name (dm/get-in state [:files file-id :name])
        current?  (= file-id (:current-file-id state))
        repaired? (contains? #{file-repaired-tag repaired-rejected-tag}
                             (dm/get-in state [:notification :tag]))]
    (cond
      (seq kept-saved)
      {:hint    (if (and current? repaired?)
                  (str (tr "workspace.notifications.file-repair-complete") " "
                       (tr "errors.save-rejected-kept-saved-changes"))
                  (tr "errors.save-rejected-kept-saved-changes"))
       :tag     (if current? kept-rejected-tag other-file-rejected-tag)
       :timeout nil}

      (and (not current?) (some? file-name))
      {:hint    (tr "errors.save-rejected-changes-undone-in-file" file-name)
       :tag     other-file-rejected-tag
       :timeout rejected-timeout-ms}

      (and current? repaired?)
      {:hint    (tr "workspace.notifications.file-repair-complete-changes-undone")
       :tag     repaired-rejected-tag
       :timeout nil}

      (and current? preexisting-damage)
      {:hint    (tr "errors.save-rejected-damaged-data")
       :tag     rejected-tag
       :timeout rejected-timeout-ms}

      :else
      {:hint    (tr "errors.save-rejected-changes-undone")
       :tag     (if current? rejected-tag other-file-rejected-tag)
       :timeout rejected-timeout-ms})))

(defn- discard-path-edit
  "Forgets the path editor's state for `id`, so leaving the edition saves
  nothing from it."
  [id]
  (ptk/reify ::discard-path-edit
    ptk/UpdateEvent
    (update [_ state]
      (update-in state [:workspace-local :edit-path] dissoc id))))

(defn- prune-removed-shapes
  "Deselects the shapes missing from the current page, closing the color
  picker that edits them, and leaves edition mode if the edited one is
  missing. A path the rollback changed (`edited` is the edited shape before
  it) leaves edition too: the editor works on its own copy of the shape,
  which still holds the reverted content. Text editors stay open and show
  the reverted text."
  [edited]
  (ptk/reify ::prune-removed-shapes
    ptk/UpdateEvent
    (update [_ state]
      (let [objects  (dsh/lookup-page-objects state)
            selected (dm/get-in state [:workspace-local :selected])
            kept     (some->> selected (into (empty selected) (filter #(contains? objects %))))]
        (cond-> state
          (some? selected)
          (assoc-in [:workspace-local :selected] kept)

          (and (not= (count selected) (count kept))
               (= :colorpicker (dm/get-in state [::modal/modal :type])))
          (dissoc ::modal/modal))))

    ptk/WatchEvent
    (watch [_ state _]
      (let [edition (dm/get-in state [:workspace-local :edition])
            shape   (get (dsh/lookup-page-objects state) edition)]
        (cond
          (nil? edition)
          (rx/empty)

          (nil? shape)
          (rx/of (dwe/clear-edition-mode))

          (and (path.state/editing? state)
               (not= edited shape))
          (rx/of (discard-path-edit edition)
                 (dwe/clear-edition-mode))

          :else
          (rx/empty))))))

(defn- compensate-commits
  "Undoes the saved `commits` of `file-id`, newest first. A loaded file gets
  a commit, applied locally; the undo of a file that is not loaded goes to
  the queue as is."
  [origin state file-id commits]
  (let [changes (pcm/compensation-changes commits)]
    (if (dsh/lookup-file-data state file-id)
      (dch/commit-changes (assoc changes
                                 :origin origin
                                 :file-id file-id
                                 :save-undo? false
                                 :tags #{::compensation}
                                 ::dch/compensation-replay true
                                 ;; Its own group, never that of an open undo transaction
                                 :undo-group (uuid/next)
                                 ;; Rollbacks also run while saves fail
                                 :ignore-save-lock true
                                 ::dch/derived-from (dch/get-commit-context state file-id)))
      (let [{:keys [file-revn base-revn file-vern features]} (peek commits)]
        (append-commit
         (pcm/queue-entry
          [(assoc changes
                  :id (uuid/next)
                  :created-at (ct/now)
                  :origin (ptk/type origin)
                  :file-id file-id
                  :file-revn file-revn
                  :base-revn base-revn
                  :file-vern file-vern
                  :features features
                  :compensation true
                  :remote-seq (dm/get-in state [:persistence :remote-seq] 0))]))))))

(defn- reloaded-s
  "Wait for the file bundle after a failed rebase. For library failures,
  wait until the reload has attempted every dependency, even if some failed."
  [stream current-file-id file-ids]
  (let [loaded? (if (every? #(= current-file-id %) file-ids)
                  (ptk/type? ::dw/bundle-fetched)
                  (ptk/type? ::dw/all-libraries-resolved))]
    (->> stream
         (rx/filter loaded?)
         (rx/take 1)
         (rx/take-until (rx/filter (ptk/type? ::dw/finalize-workspace) stream)))))

(defn- notify-rolled-back
  "Emits `::rolled-back` with `targets` after local reversion or, when a
  rebase failed, after the corresponding reload attempts finish.
  The reload replaces the whole file data, so other shapes may change too."
  [stream state rebases targets]
  (rx/defer
   (fn []
     (let [failed (into #{} (comp (map deref) (filter :failed) (map :file-id)) rebases)
           event  (ptk/data-event ::rolled-back targets)]
       (if (empty? failed)
         (rx/of event)
         (rx/map (constantly event) (reloaded-s stream (:current-file-id state) failed)))))))

(defn arm-rollback-failure
  "Arms a one-shot debug fault for a local rollback of the given pending
  commits. Neither the pending commits nor their save request changes."
  [file-id commit-ids]
  (ptk/reify ::arm-rollback-failure
    ptk/UpdateEvent
    (update [_ state]
      (assoc state ::rollback-failure {:file-id file-id :commit-ids commit-ids}))))

(defn- apply-rollback-plan
  "Events that revert the local data as `plan` says: pending commits are
  undone, saved ones undone by a new commit, and their groups leave the
  undo history."
  [origin state stream {:keys [files compensate groups undo-index reconcile]}
   {:keys [entry-id saved-file-id minimum]}]
  (let [{:keys [file-id commit-ids] :as fault} (::rollback-failure state)
        fail?   (and fault
                     (dsh/lookup-file-data state file-id)
                     (some #(contains? commit-ids (:id %))
                           (get-in files [file-id :reverted])))
        immediate-files (apply dissoc files reconcile)
        immediate-targets (pcm/rollback-targets {:files immediate-files :compensate compensate})
        rebases (mapv (fn [[fid plan]]
                        (dch/rebase-commits
                         fid (cond-> plan
                               (and fail? (= file-id fid))
                               (update-in [:undo 0 :undo-changes] conj {:type :debug-fail}))))
                      immediate-files)]
    (rx/concat
     (if fail?
       (rx/of #(cond-> % (= fault (::rollback-failure %)) (dissoc ::rollback-failure)))
       (rx/empty))
     (rx/from rebases)
     (rx/from (map (fn [[fid commits]] (compensate-commits origin state fid commits))
                   (group-by :file-id compensate)))
     (rx/of (dwu/forget-undo-groups groups undo-index))
     (if (get-preview-file-id state)
       (rx/empty)
       (rx/of (prune-removed-shapes (get (dsh/lookup-page-objects state)
                                         (dm/get-in state [:workspace-local :edition])))))
     (rx/from (map (fn [file-id]
                     (let [targets (pcm/rollback-targets {:files (select-keys files [file-id])})]
                       (reconcile-file file-id
                                       (cond-> {:rollback-targets (when (seq (:file-ids targets)) targets)}
                                         (= file-id saved-file-id)
                                         (assoc :entry-id entry-id :minimum minimum)))))
                   reconcile))
     (if (seq (:file-ids immediate-targets))
       (notify-rolled-back stream state rebases immediate-targets)
       (rx/empty)))))

(defn- rejection-base-proven?
  [state {:keys [file-id file-vern] :as entry} {:keys [answer sent-revn] :as save}]
  (let [order     (get-file-order state file-id)
        revisions (if (porder/get-saved-revn answer)
                    (porder/save-revisions sent-revn answer)
                    (porder/rejected-base sent-revn answer))]
    (and (= :apply (save-decision state entry save revisions order))
         (or (not (:repair answer))
             (not-any? unsafe-repair-undo? (pcm/pending-commits (:persistence state) file-id file-vern))))))

(defn- rollback-rejected
  "Reverts the commits `rejected` in the save of `entry`, the later commits
  of its file and the rest of their undo groups. Pending commits are undone
  and dropped, saved ones undone by a new commit, which also covers the
  later saved commits of each file when safe; the groups leave the undo
  history and the user gets a warning."
  [{:keys [id file-id file-vern] :as entry} rejected {:keys [answer request-id] :as save}]
  (let [plan (volatile! nil)]
    (ptk/reify ::rollback-rejected
      ptk/UpdateEvent
      (update [_ state]
        ;; A save made on a version a restore replaced: the reloaded data
        ;; holds none of it, so there is nothing to revert
        (if (or (not (save-attempt-current? state id request-id))
                (stale-commit? state entry)
                (get-library-restore state file-id))
          state
          (let [rejected (cond-> rejected
                           (not (rejection-base-proven? state entry save))
                           (assoc :uncertain true)
                           (:repair answer)
                           (assoc :repair-vern file-vern))
                plan'    (pcm/rollback-plan (:persistence state) entry
                                            (assoc rejected :preview-file-id (get-preview-file-id state)))]
            (vreset! plan plan')
            (-> state
                (update :persistence pcm/without-rolled-back entry plan')
                (update-in [:persistence :index id]
                           assoc ::save-result save ::rollback-pending true)))))

      ptk/WatchEvent
      (watch [it state stream]
        (if-let [{:keys [files groups compensate kept-saved] :as plan} @plan]
          (rx/concat
           (rx/of (rejected-event state file-id rejected)
                  (ptk/data-event ::save-rejected
                                  {:undo-groups groups
                                   :file-ids (into (set (keys files)) (map :file-id)
                                                   (concat compensate kept-saved))}))
           (apply-rollback-plan it state stream plan
                                {:entry-id id :saved-file-id file-id
                                 :minimum (or (porder/get-saved-revn answer) (:revn answer))}))
          (rx/empty)))

      ptk/EffectEvent
      (effect [_ state _]
        (when-let [plan @plan]
          (let [{:keys [error commit-ids]} rejected
                {:keys [hint tag timeout]} (rejection-notice state file-id rejected plan)]
            (errors/flash :cause (ex-info "The server rejected some changes"
                                          (merge error
                                                 {:file-id file-id
                                                  :commit-ids commit-ids}
                                                 (pcm/rollback-summary plan)))
                          :type :unhandled
                          :level :warning
                          :timeout timeout
                          :tag tag
                          :report-link? true
                          :hint hint)))))))

(defn- update-file-request
  "Issues the `update-file-v2` request, tracked as active for its lifetime."
  [request-id params]
  (rx/create
   (fn [subscriber]
     (swap! active-requests conj request-id)
     (let [source       (try
                          (rp/cmd! :update-file-v2 params)
                          (catch :default cause
                            (rx/throw cause)))
           subscription (.subscribe source subscriber)]
       (fn []
         (swap! active-requests disj request-id)
         (rx/dispose! subscription))))))

(defn- attempt-state
  "Classifies what should happen with a queued commit before sending it.
  The attempt stamp and the send decision both read this, so a commit is
  only ever stamped with a request that is actually going to be sent."
  [state commit-id]
  (let [commit (dm/get-in state [:persistence :index commit-id])]
    (cond
      (= :error (dm/get-in state [:persistence :status]))  :halted
      (nil? commit)                                        :missing-commit
      (::acknowledged commit)                              :acknowledged
      (contains? @active-requests (::request-id commit))   :in-flight
      ;; Saved, waiting for the changes stored before it
      (or (::save-result commit)
          (:confirmed commit))                            :in-flight
      (or (get-reconciliation state (:file-id commit))
          (get-library-restore state (:file-id commit))
          ;; Backoff is armed before the deferred read is admitted.
          (get-admission-recovery state commit)
          ;; The read's continuation must classify the finished request
          ;; before another runner (for example on reconnect) can send it.
          (when-let [failure (::failed-for-restore commit)]
            (and (library-link-current? state (:file-id commit) failure)
                 (not (stale-commit? state commit)))))
      :waiting-for-read
      (or (empty? (:commits commit))
          (stale-commit? state commit))                    :stale
      (not (dm/get-in state [:permissions :can-edit]))     :permission-denied
      :else                                                :ready)))

(defn- save-commits
  "Projects captured commit metadata and redo onto the save contract. Undo
   stays local. A commit without forward changes has nothing to save."
  [commits]
  (into []
        (comp (filter (comp seq :redo-changes))
              (map (fn [{:keys [id base-revn undo-group revision-tags redo-changes] :as commit}]
                     {:commit-id id
                      :base-revn base-revn
                      :undo-group (get commit :revision-undo-group undo-group)
                      :tags (into [] (filter #(contains? revision-tags %)) rc/editor-tags)
                      :changes (vec redo-changes)})))
        commits))

(defn- classify-save-failure
  [commit-id cause elapsed-ms]
  (if (transient-error? (ex-data cause))
    (persistence-transient-failure commit-id cause elapsed-ms)
    (persistence-failed commit-id cause)))

(defn- save-attempt-failed
  "Routes a failed attempt to send `commit-id`, which took `elapsed-ms`. A
  commit made on a version a restore replaced is dropped instead: the
  reloaded file does not hold it and no resend can save it."
  [commit-id request-id cause elapsed-ms]
  (ptk/reify ::save-attempt-failed
    ptk/UpdateEvent
    (update [_ state]
      (if (save-attempt-current? state commit-id request-id)
        (let [data       (ex-data cause)
              path       [:persistence :index commit-id]
              entry      (get-in state path)
              file-id    (:file-id entry)
              scope      (::request-library-scope entry)
              demand     (get-library-restore state file-id)
              same-link? (and demand (library-link-current? state file-id scope))
              admission? (= :rate-limit (or (:cause-type data) (:type data)))]
          (cond-> state
            admission?
            (assoc-in (conj path ::failed-before-write) true)

            same-link?
            (assoc-in (conj path ::failed-for-restore)
                      (assoc scope :request-id request-id :cause cause :elapsed-ms elapsed-ms))

            (and demand (not same-link?))
            ;; Keep the finished attempt identifiable if the new link's
            ;; read replaces its version, without giving that read the failure.
            (assoc-in (conj path ::failed-for-other-link) request-id)

            (and (transient-error? data)
                 ;; Admission rate limits run before the command. A SQL
                 ;; timeout can instead come from audit after commit.
                 (not admission?))
            (d/update-in-when path assoc ::uncertain true)))
        state))

    ptk/WatchEvent
    (watch [_ state _]
      (when (save-attempt-current? state commit-id request-id)
        (let [{:keys [file-id] :as commit} (dm/get-in state [:persistence :index commit-id])
              demand (get-library-restore state file-id)]
          (cond
            (stale-commit? state commit)
            (rx/of (commit-persisted commit))

            demand
            (let [same-link? (= request-id (:request-id (::failed-for-restore commit)))
                  read       (if (and (not same-link?) (nil? (:data (get-live-file state file-id))))
                               (ptk/data-event ::library-save-failed commit-id)
                               (reconcile-file file-id (assoc (select-keys demand [:load-id :library-link-id])
                                                              :retry true :completed-save true)))]
              (if same-link?
                (rx/of read)
                ;; The new link owns the read, but not the failed request.
                ;; Classify the failure before the read can wake the runner.
                (rx/of (classify-save-failure commit-id cause elapsed-ms) read)))

            :else
            (let [failure (classify-save-failure commit-id cause elapsed-ms)]
              (if-let [rebase (get-admission-recovery state commit)]
                (rx/of failure
                       (reconcile-file file-id {:rebase-scope (get-rebase-scope rebase)}))
                (rx/of failure)))))))))

(defn- send-queued-commit
  "Sends one queued commit and maps its outcome to persistence events."
  [request-id {:keys [session-id workspace-load-id] :as state}
   {:keys [id file-id file-revn file-vern features commits] :as commit}]
  (let [sent-at     (inst-ms (ct/now))
        sent-revn   (max file-revn (get @revn-data file-id 0)
                         (:revn (get-live-file state file-id) 0))
        order       (get-file-order state file-id)
        base-proven (porder/proven-base? order sent-revn)
        params      {:id file-id
                     :revn sent-revn
                     :vern file-vern
                     :session-id session-id
                     :features features
                     :commits (save-commits commits)}]
    ;; UI read-only mode does not invalidate already queued edits. An entry
    ;; left with no forward changes settles without a POST.
    (if (empty? (:commits params))
      (rx/of (commit-persisted commit))
      (->> (update-file-request request-id params)
           ;; Fails an unanswered request as a transient network error, so the
           ;; retry path resends it instead of blocking the queue.
           (rx/timeout save-request-timeout-ms
                       (rx/throw (ex-info "The save request timed out"
                                          {:type :network
                                           :code :save-request-timeout
                                           :file-id file-id})))
           (rx/take 1)
           ;; Without a valid confirmation, the outcome of the save is unknown.
           (rx/if-empty nil)
           (rx/mapcat (fn [answer]
                        (if (porder/valid-save-response? params answer)
                          (let [result {:answer answer
                                        :request-id request-id
                                        :sent-revn sent-revn
                                        :vern file-vern
                                        :base-id (:base-id order)
                                        :base-proven base-proven
                                        :load-id workspace-load-id}]
                            (rx/concat
                             (if-let [rejected (:rejected answer)]
                               (rx/of (rollback-rejected commit rejected result))
                               (rx/empty))
                             (rx/of (begin-opt-in-settlement id result))))
                          (rx/throw (ex-info "The save response does not confirm the requested changes"
                                             {:type :persistence
                                              :code :invalid-save-response
                                              :file-id file-id})))))
           (rx/catch (fn [cause]
                       (rx/of (save-attempt-failed id request-id cause (- (inst-ms (ct/now)) sent-at)))))))))

(defn- persist-commit
  "Sends the queued commit, stamping the attempt first. A commit whose
  earlier request is no longer in flight can be sent again, even when
  the outcome of that request is uncertain. The IDs stay the same, but
  the server does not use them to deduplicate requests.
  Carries an optional `:token`: retry timers pass the episode token, and a
  stale token (superseded episode) stays silent instead of sending or
  failing."
  [commit-id & {:keys [token]}]
  (let [request-id (uuid/next)
        sent-file  (volatile! nil)]
    (ptk/reify ::persist-commit
      IDeref
      (-deref [_] @sent-file)

      ptk/UpdateEvent
      (update [_ state]
        (let [{:keys [retry-for retry-token]} (:persistence state)]
          (if (or (nil? token) (= token retry-token))
            (case (attempt-state state commit-id)
              ;; Stamp the attempt before any I/O, so a request in flight is
              ;; never sent twice in parallel.
              :ready (let [file-id (get-in state [:persistence :index commit-id :file-id])
                           file    (get-live-file state file-id)
                           scope   (when-let [consumer (:library-of file)]
                                     {:library-consumer consumer
                                      :load-id (:workspace-load-id state)
                                      :library-link-id (:library-link-id file)})]
                       (vreset! sent-file file-id)
                       (cond-> (-> state
                                   (update-in [:persistence :index commit-id]
                                              #(-> %
                                                   (assoc ::request-id request-id ::request-library-scope scope)
                                                   (dissoc ::failed-for-restore ::failed-for-other-link
                                                           ::failed-before-write)))
                                   (update :persistence dissoc :retry-after-read))
                         (and (= file-id (:file-id (get-catch-up state))) (:token (get-catch-up state)))
                         (update-in [:persistence :catch-up]
                                    #(-> % (assoc :reconnected true) (dissoc :token :in-flight-reconnect)))))
              :waiting-for-read
              (cond-> state
                (and token (= commit-id retry-for))
                (assoc-in [:persistence :retry-after-read] token))
              state)
            state)))

      ptk/WatchEvent
      (watch [_ state _]
        (let [commit (dm/get-in state [:persistence :index commit-id])
              fail   (fn [code hint]
                       (rx/of (persistence-failed commit-id
                                                  (ex-info hint {:type :persistence
                                                                 :code code
                                                                 :commit-id commit-id
                                                                 :file-id (:file-id commit)
                                                                 :unsaved-commits (count-unsaved-commits state)}))))]
          (if (and (some? token)
                   (not= token (dm/get-in state [:persistence :retry-token])))
            ;; Stale retry timer: its episode was superseded. Stay silent.
            (rx/empty)
            (case (attempt-state state commit-id)
              :halted            (rx/empty)
              :missing-commit    (fail :missing-commit "A queued save has no change data")
              :acknowledged      (rx/of (commit-persisted commit))
              ;; The original request or the file read owns the next step.
              (:in-flight :waiting-for-read) (rx/empty)
              ;; Made on a version a restore replaced, or already emptied by it
              :stale             (rx/of (commit-persisted commit))
              :permission-denied (fail :save-permission-denied "Edit permission was lost before changes could be saved")
              :ready             (send-queued-commit request-id state commit))))))))


(defn- run-persistence-task
  []
  (ptk/reify ::run-persistence-task
    ptk/WatchEvent
    (watch [_ state stream]
      (let [queue (-> state :persistence :queue)]
        (cond
          (= :error (dm/get-in state [:persistence :status]))
          (rx/empty)

          (seq queue)
          (let [commit-id (peek queue)
                stoper-s (rx/merge
                          (rx/filter (ptk/type? ::run-persistence-task) stream)
                          (rx/filter (ptk/type? ::error) stream))]

            (log/dbg :hint "run-persistence-task" :commit-id (dm/str commit-id))
            (->> (rx/merge
                  (->> stream
                       (rx/filter (ptk/type? ::commit-persisted))
                       (rx/map deref)
                       (rx/filter #(= commit-id (:id %)))
                       (rx/take 1)
                       (rx/mapcat (fn [_]
                                    ;; A save that lands shows the connection
                                    ;; is back: the failure warning goes away.
                                    (rx/of (discard-commit commit-id)
                                           (ntf/hide :tag errors/persistence-failed-tag)
                                           (run-persistence-task)))))
                  (rx/of (persist-commit commit-id)))
                 (rx/take-until stoper-s)))

          :else
          (rx/of (update-status :saved)
                 (ntf/hide :tag reconnecting-tag)))))))

(defn- resume-persistence
  "Starts the queue again. A `recovering` resume is an attempt of the slow
  cycle, which sends once instead of starting a backoff episode."
  ([] (resume-persistence false))
  ([recovering]
   (ptk/reify ::resume-persistence
     ptk/UpdateEvent
     (update [_ state]
       (update state :persistence
               (fn [pstate]
                 (-> pstate
                     (dissoc :error :attempts :retry-token :retry-for :retry-after-read)
                     (assoc :run-id (uuid/next)
                            :status :saving
                            :recovering recovering)
                     (update :last-progress-at d/nilv (inst-ms (ct/now)))))))
     ptk/WatchEvent
     (watch [_ _ _]
       (rx/of (run-persistence-task))))))

(defn- slow-retry-cycle
  "Resumes a failed queue after `slow-retry-delay-ms`, unless the queue is
  resumed some other way, persistence restarts or the workspace closes."
  [stream]
  (let [stopper-s (rx/merge
                   (rx/filter (ptk/type? ::resume-persistence) stream)
                   (rx/filter (ptk/type? ::initialize-persistence) stream)
                   (rx/filter (ptk/type? ::dw/finalize-workspace) stream))]
    (->> (rx/timer slow-retry-delay-ms)
         (rx/map (fn [_] (resume-persistence true)))
         (rx/take-until stopper-s))))

(defn- suspend-retries
  "Stops retrying when the workspace closes. A pending backoff timer goes
  stale, and no backoff or slow cycle is armed until a file is opened
  again. Queued edits stay queued and a request in flight still lands."
  []
  (ptk/reify ::suspend-retries
    ptk/UpdateEvent
    (update [_ state]
      (update state :persistence
              #(-> %
                   (assoc :suspended true)
                   (dissoc :retry-token :retry-after-read))))))

(defn- restore-retries
  "Lets failed saves be retried again once a file is opened."
  []
  (ptk/reify ::restore-retries
    ptk/UpdateEvent
    (update [_ state]
      (update state :persistence dissoc :suspended))))

(defn- release-failed-file
  "Drops the queued commits of the file whose save failed terminally.

  This runs when the user opens a file again, not at failure time. The
  failure itself stays visible, because `wait-persisted-or-error` must keep
  rejecting: callers use it to avoid snapshotting a file whose edits were
  never saved. What must not survive is the halt. Left in place, the failed
  commits sit at the head of the queue forever and, because the queue is
  shared, they also block the pending edits of every other file.

  With `revert?` the file is still open with the released edits applied,
  so they are rolled back as a rejection would be: undone on screen and
  cut from the undo history."
  [revert?]
  (let [plan (volatile! nil)]
    (ptk/reify ::release-failed-file
      ptk/UpdateEvent
      (update [_ state]
        (let [pstate    (:persistence state)
              commit-id (get-in pstate [:error :commit-id])
              file-id   (get-in pstate [:index commit-id :file-id])
              plan'     (when (and revert? file-id)
                          (pcm/release-plan pstate file-id (get-preview-file-id state)))]
          (vreset! plan plan')
          (assoc state :persistence
                 (-> (if plan'
                       (pcm/without-rolled-back pstate {:file-id file-id} plan')
                       pstate)
                     (drop-file-commits file-id)
                     (pcm/prune-remote-changes file-id)
                     (dissoc :failing-since :slow-failures)))))

      ptk/WatchEvent
      (watch [it state stream]
        (if-let [plan @plan]
          (apply-rollback-plan it state stream plan nil)
          (rx/empty))))))

(defn- queue-needs-a-runner?
  "True when the queue still holds commits that nobody is sending.

  The runner does not survive a subscription teardown, so both
  initialization and recovery hit this. A halted queue is excluded: the
  halt is lifted by `recover-persistence`, which has its own triggers. A
  retrying episode is excluded too: its backoff timer owns the recovery,
  or `recover-persistence` resumes it when retries were suspended."
  [{:keys [queue status]}]
  (and (seq queue)
       (not= :error status)
       (not= :retrying status)))

(defn forget-other-versions
  "Forgets the commits of the freshly loaded `file` made on another version
  (`pcm/without-other-versions`), so no rollback or rebase replays them on
  the loaded data. A pending status with nothing left to save turns saved."
  [state {:keys [id vern]}]
  (update state :persistence
          #(-> %
               (pcm/without-other-versions id vern)
               (settle-empty-pending))))

(defn pending-file-changes
  "Queued and buffered edits to restore into a freshly loaded file, oldest
  first. Only edits of the loaded version belong in its data. A
  permanently failed file is excluded because recovery releases its edits."
  [{:keys [persistence]} {:keys [id vern]}]
  (let [{:keys [queue index buffer status error]} persistence
        failed-file-id (get-in index [(:commit-id error) :file-id])
        of-file?       #(and (= id (:file-id %))
                             (= vern (:file-vern %)))]
    (if (and (= :error status)
             (= id failed-file-id)
             (not (slow-retry-pending? persistence)))
      []
      (-> []
          (into (comp (map #(get index %))
                      (remove #(or (:confirmed %) (::acknowledged %)))
                      (filter of-file?)
                      (mapcat :commits)
                      (mapcat :redo-changes))
                queue)
          (into (comp (filter of-file?)
                      (mapcat :redo-changes))
                buffer)))))

(defn- initialize-persistence-state
  "Brings persistence to a coherent starting shape when the workspace
  mounts.

  Deliberately leaves a halted or retrying queue alone. Lifting a halt is
  `recover-persistence`'s job, and it waits for the user to open a file, so
  doing it here would release edits the moment the view mounts rather than
  when the user acts on them."
  []
  (ptk/reify ::initialize-persistence-state
    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [queue status run-id buffer]} (:persistence state)]
        (rx/concat
         (cond
           ;; A commit left queued by a previous session, with no runner.
           (queue-needs-a-runner? (:persistence state))
           (rx/of (resume-persistence))

           ;; Nothing queued and nothing in flight: there is nothing to save.
           (and (empty? queue)
                (empty? buffer)
                (not= status :error)
                (or run-id (#{:pending :saving} status)))
           (rx/of (update-status :saved))

           :else
           (rx/empty))
         ;; Queues the commits a previous session left buffered
         (if (seq buffer)
           (rx/of (flush-buffer))
           (rx/empty)))))))

(defn- notify-kept-failure
  "Shows the save failure the queue keeps again, so the count of unsaved
  changes replaces the notice the role change shows."
  []
  (ptk/reify ::notify-kept-failure
    ptk/EffectEvent
    (effect [_ state _]
      (let [error (dm/get-in state [:persistence :error])]
        (errors/flash-persistence (ex-info (:hint error) error))))))

(defn- recover-persistence
  "Lifts a halted queue when a file is opened again or the role changes.

  Leaving the workspace suspends retries (`suspend-retries`), so opening a
  file (`opened-file?`) restores them, resends a retrying episode whose
  backoff was cut short, and sends a failure the slow cycle still covers
  (`slow-retry-pending?`) once more instead of dropping it.

  Every other terminal failure is permanent for that file: permission lost,
  file gone, or changes the server refuses. None of them can succeed on a
  resend, so opening a file releases them instead of replaying them.
  Retaining them until here is deliberate: it is what keeps
  `wait-persisted-or-error` rejecting, which is what stops
  `workspace/versions.cljs` from building a snapshot out of unsaved edits.

  A lost permission is not a temporary condition. The backend raises
  `:not-found` for it, and replaying the save to find that out routes the
  user to the exception page. A role change that leaves the user a viewer
  keeps those edits; the one that brings edit rights back releases them."
  [opened-file?]
  (ptk/reify ::recover-persistence
    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [queue status run-id suspended]} (:persistence state)]
        (rx/concat
         (if (and opened-file? suspended)
           (rx/of (restore-retries))
           (rx/empty))
         (cond
           ;; A live retry episode owns its recovery through the backoff
           ;; scheduler; resuming here would bypass the attempt budget.
           ;; A suspended one has no scheduler left.
           (= :retrying status)
           (if (and opened-file? suspended)
             (rx/of (resume-persistence))
             (rx/empty))

           (slow-retry-pending? (:persistence state))
           (rx/of (resume-persistence true))

           ;; A viewer's edits wait for edit rights to come back, still
           ;; queued and on screen.
           (and (not opened-file?)
                (= :save-permission-denied (dm/get-in state [:persistence :error :code]))
                (not (dm/get-in state [:permissions :can-edit])))
           (rx/of (notify-kept-failure))

           ;; An opened file was loaded without the released edits; one
           ;; still open shows them, so they are reverted.
           (= :error status)
           (rx/of (release-failed-file (not opened-file?)) (resume-persistence))

           (queue-needs-a-runner? (:persistence state))
           (rx/of (resume-persistence))

           (and (empty? queue) (or run-id (#{:pending :saving} status)))
           (rx/of (update-status :saved))

           :else
           (rx/empty)))))))

(defn- merge-commit
  "One queue entry per file and version: a save carries one version."
  [buffer]
  (->> (rx/from (group-by (juxt :file-id :file-vern) buffer))
       (rx/map (fn [[_ commits]]
                 (pcm/queue-entry
                  (mapv (fn [commit]
                          (-> commit
                              (update :undo-changes mch/merge-reg-objects)
                              (update :redo-changes mch/merge-reg-objects)))
                        commits))))))

(defn- flush-buffer
  "Queues the buffered commits, merged into one queue entry per file.

  Skips while `:layout-worker` reflow is in flight so a component sync
  is not saved before other-page worker layout has committed geometry."
  []
  (ptk/reify ::flush-buffer
    ptk/WatchEvent
    (watch [_ state _]
      (cond
        (wrf/layout-worker-pending?)
        (rx/empty)

        :else
        (if-let [buffer (seq (dm/get-in state [:persistence :buffer]))]
          (->> (merge-commit buffer)
               (rx/map append-commit))
          (rx/empty))))))

(defn- resume-on-online
  "Re-enters the runner for a retrying episode when the browser reports
  connectivity back, instead of waiting out the backoff. Terminal failures
  stay terminal: only a live `:retrying` episode resumes, never one
  suspended outside the workspace."
  []
  (ptk/reify ::resume-on-online
    ptk/WatchEvent
    (watch [_ state _]
      (let [{:keys [status queue suspended]} (:persistence state)]
        (if (and (seq queue) (= :retrying status) (not suspended))
          (rx/of (run-persistence-task))
          (rx/empty))))))

(defn- sync-unload-guard
  "Turns the browser's leave-page warning on while edits are unsaved:
  buffered, queued, or retained after a failed save."
  []
  (ptk/reify ::sync-unload-guard
    ptk/EffectEvent
    (effect [_ state _]
      (if (or (seq (dm/get-in state [:persistence :buffer]))
              (seq (dm/get-in state [:persistence :queue])))
        (swap! st/ongoing-tasks conj :persistence)
        (swap! st/ongoing-tasks disj :persistence)))))

(defn- sync-reflow-unload-guard
  "Holds the leave-page warning while `:layout-worker` reflow is open,
  even if the persistence buffer was emptied."
  []
  (ptk/reify ::sync-reflow-unload-guard
    ptk/EffectEvent
    (effect [_ _ _]
      (if (wrf/layout-worker-pending?)
        (swap! st/ongoing-tasks conj :reflow)
        (swap! st/ongoing-tasks disj :reflow)))))

(defn- persist-buffered
  "Forces a save when local commits wait in the buffer.

  No-ops while other-page worker layout is pending; a flush runs when
  that layout settles."
  []
  (ptk/reify ::persist-buffered
    ptk/WatchEvent
    (watch [_ state _]
      (if (and (seq (dm/get-in state [:persistence :buffer]))
               (not (wrf/layout-worker-pending?)))
        (rx/of ::force-persist)
        (rx/empty)))))

(defn leave-signals
  "Emits when the tab is hidden or the window loses focus: another tab or
  app, a plugin iframe, a closed laptop. Empty outside the browser."
  []
  (if (and (exists? js/window) (exists? js/document))
    (rx/merge
     (->> (rx/from-event js/document "visibilitychange")
          (rx/filter #(= "hidden" (.-visibilityState js/document))))
     (rx/from-event js/window "blur"))
    (rx/empty)))

(defn team-permissions-change?
  "True when `event` changes what the session can do in a team: a role
  change or a permissions change pushed by the backend."
  [event]
  (or (ptk/type? ::dc/change-team-role event)
      (ptk/type? ::dc/change-team-permissions event)))

(defn open-file-team-change?
  "True when `event`, a team permissions change, is about the team of the
  open file. A change to any other team leaves the open file's saves as
  they are."
  [state event]
  (and (team-permissions-change? event)
       (= (:team-id (deref event)) (:current-team-id state))))

(defn- on-open-file-team-change
  "Emits `event` when `change` is about the team of the open file."
  [change event]
  (ptk/reify ::on-open-file-team-change
    ptk/WatchEvent
    (watch [_ state _]
      (if (open-file-team-change? state change)
        (rx/of event)
        (rx/empty)))))

(defn initialize-persistence
  []
  (ptk/reify ::initialize-persistence
    ptk/WatchEvent
    (watch [_ _ stream]
      (log/debug :hint "initialize persistence")
      (let [stoper-s (rx/filter (ptk/type? ::initialize-persistence) stream)

            local-commits-s
            (->> stream
                 (rx/filter dch/commit?)
                 (rx/map deref)
                 (rx/filter #(= :local (:source %)))
                 (rx/filter (complement empty?))
                 (rx/filter persistable-commit?)
                 (rx/share))

            notifier-s
            (rx/merge
             (->> local-commits-s
                  (rx/debounce 3000)
                  (rx/tap #(log/trc :hint "persistence beat")))
             (->> stream
                  (rx/filter #(= % ::force-persist))))]

        (rx/merge
         (rx/of (initialize-persistence-state))

         (->> stream
              (rx/filter (ptk/type? ::dw/finalize-workspace))
              (rx/map (fn [_] (suspend-retries)))
              (rx/take-until stoper-s))

         (->> stream
              (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                              (ptk/type? ::dw/initialize-workspace %)))
              (rx/map (fn [_] (abandon-view-reconciliations)))
              (rx/take-until stoper-s))

         (->> stream
              (rx/filter (ptk/type? ::dw/bundle-fetched))
              (rx/map (fn [event] (settle-replaced-head (:file-id @event))))
              (rx/take-until stoper-s))

         (->> stream
              (rx/filter #(or (ptk/type? ::discard-commit %)
                              (ptk/type? :app.main.data.workspace.versions/enter-preview %)))
              (rx/map (fn [event]
                        (ptk/reify ::resume-catch-up
                          ptk/WatchEvent
                          (watch [_ state _]
                            (when-let [{:keys [file-id load-id]} (get-catch-up state)]
                              (if (ptk/type? ::discard-commit event)
                                (rx/of (request-catch-up file-id load-id {}))
                                (rx/of (reconcile-file file-id {:check-restore true}))))))))
              (rx/take-until stoper-s))

         (->> stream
              (rx/filter (ptk/type? ::dw/workspace-initialized))
              (rx/map (fn [_] (recover-persistence true)))
              (rx/take-until stoper-s))

         (->> stream
              (rx/filter team-permissions-change?)
              (rx/map #(on-open-file-team-change % (recover-persistence false)))
              (rx/take-until stoper-s))

         (->> (rx/interval saving-check-interval-ms)
              (rx/map (fn [_] (check-persistence)))
              (rx/take-until stoper-s))

         ;; The browser knows when connectivity returns: re-enter the
         ;; runner for a retrying episode instead of waiting out the
         ;; backoff. No `window` outside the browser (tests, SSR).
         (or (when (exists? js/window)
               (->> (rx/from-event js/window "online")
                    (rx/map (fn [_] (resume-on-online)))
                    (rx/take-until stoper-s)))
             (rx/empty))

         (->> notifier-s
              (rx/map #(ptk/data-event ::persistence-notification))
              (rx/take-until stoper-s))

         ;; Sends the buffered edits when the user leaves the tab or window.
         (->> (leave-signals)
              (rx/map (fn [_] (persist-buffered)))
              (rx/take-until stoper-s))

         ;; Syncs the leave-page warning on every buffer and queue change
         (->> (rx/merge
               (rx/of nil)
               (->> stream
                    (rx/filter #(or (ptk/type? ::buffer-commit %)
                                    (ptk/type? ::append-commit %)
                                    (ptk/type? ::discard-commit %)
                                    (ptk/type? ::rollback-rejected %)
                                    (ptk/type? ::release-failed-file %)
                                    (ptk/type? ::reconcile-file %)
                                    (ptk/type? ::reconciliation-result %)
                                    (ptk/type? ::dw/bundle-fetched %)))))
              (rx/map (fn [_] (sync-unload-guard)))
              (rx/take-until stoper-s))

         ;; Hold unload while other-page worker layout is open; flush when it
         ;; drains so sync+other-page geometry save together.
         (->> (wrf/layout-worker-pending-s)
              (rx/merge-map (fn [pending?]
                              (rx/concat
                               (rx/of (sync-reflow-unload-guard))
                               (if pending?
                                 (rx/empty)
                                 (rx/of (flush-buffer))))))
              (rx/take-until stoper-s))

         ;; Locks the workspace while saves fail and the user can edit
         (->> stream
              (rx/filter #(or (ptk/type? ::update-status %)
                              (ptk/type? ::persistence-failed %)
                              (ptk/type? ::resume-persistence %)
                              (ptk/type? ::discard-commit %)))
              (rx/map (fn [_] (plk/sync-failure-lock)))
              (rx/take-until stoper-s))

         (->> stream
              (rx/filter team-permissions-change?)
              (rx/map #(on-open-file-team-change % (plk/sync-failure-lock)))
              (rx/take-until stoper-s))

         (->> local-commits-s
              (rx/debounce 200)
              (rx/map (fn [_]
                        (update-status :pending)))
              (rx/take-until stoper-s))

         ;; Buffers local commits; each notification queues the buffer
         (->> local-commits-s
              (rx/map buffer-commit)
              (rx/take-until stoper-s))

         (->> notifier-s
              (rx/map (fn [_] (flush-buffer)))
              (rx/take-until stoper-s)
              (rx/finalize (fn []
                             (log/debug :hint "finalize persistence: changes watcher"))))

         ;; Here we track all incoming remote commits for maintain
         ;; updated the local state with the file revn
         (->> stream
              (rx/filter dch/commit?)
              (rx/map deref)
              (rx/filter #(= :remote (:source %)))
              (rx/mapcat (fn [{:keys [file-id file-revn redo-changes]}]
                           (rx/of (record-remote-changes file-id file-revn redo-changes)
                                  (update-file-revn file-id file-revn))))
              (rx/take-until stoper-s)))))))
