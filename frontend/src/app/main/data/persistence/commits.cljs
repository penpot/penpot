;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.persistence.commits
  "Pure functions over the commits of the persistence state: buffered,
  queued and saved ones, and the plan to roll some of them back."
  (:require
   [app.common.data :as d]
   [app.main.data.persistence.replay :as replay]))

(def ^:private entry-keys
  "Keys a queue entry keeps of the first commit merged into it."
  [:id :created-at :origin :features :file-id :file-revn :file-vern
   :library-origin :library-read-not-found])

(def ^:private commit-keys
  "Keys a queue entry keeps of each of its commits."
  [:id :origin :undo-group :redo-changes :undo-changes :remote-seq :undo-index :undo-boundary
   :undo-uncertain :stale-move-base :compensation :replay-base :replay-targets
   :replay-proof :set-clock-proof :base-revn :revision-tags :revision-undo-group])

(def ^:private saved-keys
  "Keys a saved commit takes from its queue entry."
  [:file-id :file-revn :file-vern :features])

(defn queue-entry
  "Merges `commits` of one file, oldest first, into a queue entry. Commits
  with an explicitly empty forward change have nothing to send and stay out
  of the entry."
  [[commit :as commits]]
  (let [commits (filterv #(or (not (contains? % :redo-changes))
                              (seq (:redo-changes %)))
                         commits)
        head    (or (first commits) commit)]
    (-> (select-keys head entry-keys)
        (assoc :commits (mapv #(select-keys % commit-keys) commits)))))

(defn- of-version?
  [file-id vern commit]
  (and (= file-id (:file-id commit))
       (= vern (:file-vern commit))))

(defn- get-pending-commits
  [{:keys [queue index buffer]} matches?]
  (let [xf:queued (comp (map #(get index %))
                        (remove :confirmed)
                        (filter matches?)
                        (mapcat :commits))]
    (-> []
        (into xf:queued queue)
        (into (filter matches?) buffer))))

(defn pending-commits
  "Unconfirmed commits of `file-id`, oldest first: queued, then buffered.
  With `vern`, only commits of that exact version, including nil."
  ([pstate file-id]
   (get-pending-commits pstate #(= file-id (:file-id %))))
  ([pstate file-id vern]
   (get-pending-commits pstate (partial of-version? file-id vern))))

(defn- pending-files
  "Files with unsaved commits."
  [{:keys [queue index buffer]}]
  (-> #{}
      (into (comp (map #(get index %))
                  (remove :confirmed)
                  (filter (comp seq :commits))
                  (map :file-id))
            queue)
      (into (map :file-id) buffer)))

(defn- update-file-commits
  [pstate file-id vern f]
  (let [matches? (partial of-version? file-id vern)
        update-all #(mapv (fn [commit] (if (matches? commit) (f commit) commit)) %)]
    (-> pstate
        (d/update-when :index d/update-vals
                       (fn [entry]
                         (cond-> entry
                           (matches? entry)
                           (update :commits #(mapv f %)))))
        (d/update-when :buffer update-all)
        (d/update-when :saved update-all))))

(defn mark-undo-uncertain
  "Marks the tracked commits of `file-id` and `vern`: a repair or a fresh
  server base may make their absolute undo changes unsafe."
  [pstate file-id vern]
  (update-file-commits pstate file-id vern #(assoc % :undo-uncertain true)))

(defn mark-stale-move-undo
  "Marks only the pending inverses whose sibling order the peer changed.
  The base identifies where reusing one needs save-aware recovery."
  [pstate file-id vern base-id ids]
  (update-file-commits pstate file-id vern
                       (fn [commit]
                         (cond-> commit
                           (contains? ids (:id commit))
                           (assoc :undo-uncertain true :stale-move-base base-id)))))

(defn without-unsent-compensations
  "Drops compensations of this version that have never been sent. A
  queue entry left empty stays in place for the runner to acknowledge."
  [pstate file-id vern unsent?]
  (let [matches? (partial of-version? file-id vern)
        trim     #(into [] (remove :compensation) %)]
    (-> pstate
        (d/update-when :index d/update-vals
                       (fn [entry]
                         (if (and (matches? entry) (unsent? entry))
                           (update entry :commits trim)
                           entry)))
        (d/update-when :buffer
                       #(into [] (remove (fn [commit]
                                           (and (:compensation commit) (matches? commit)))) %)))))

(defn prune-remote-changes
  "Forgets the remote changes of `file-id` older than its oldest pending
  commit, which a rollback never applies again."
  [pstate file-id]
  (if-let [since (some-> (first (pending-commits pstate file-id)) :remote-seq)]
    (d/update-in-when pstate [:remote-changes file-id]
                      (fn [entries] (into [] (filter #(> (:seq %) since)) entries)))
    (update pstate :remote-changes dissoc file-id)))

(defn without-other-versions
  "`pstate` without the commits of `file-id` made on a version other than
  `vern`, the one just loaded: a restore replaced it, so they are not in
  the data and the server refuses them. Their queue entries stay, emptied,
  for the runner to settle the one in flight and skip the rest."
  [pstate file-id vern]
  (let [other?  #(and (= file-id (:file-id %))
                      (not= vern (:file-vern %)))
        emptied (into {}
                      (keep (fn [id]
                              (let [entry (get-in pstate [:index id])]
                                (when (and (other? entry) (seq (:commits entry)))
                                  [id (assoc entry :commits [])]))))
                      (:queue pstate))]
    (if (or (seq emptied)
            (some other? (:buffer pstate))
            (some other? (:saved pstate)))
      (-> pstate
          (update :index merge emptied)
          (update :buffer #(into [] (remove other?) %))
          (update :saved #(into [] (remove other?) %))
          (prune-remote-changes file-id))
      pstate)))

(defn- saved-commits
  "The `commits` of `entry` as saved commits, with the batch's file context
  and each commit's own base and revision metadata."
  [entry commits]
  (let [file (select-keys entry saved-keys)]
    (map #(merge % file) commits)))

(defn- from-first-per-file
  "`commits`, oldest first, from the first one of each file that matches
  `pred` on, in their order."
  [pred commits]
  (let [started (volatile! #{})]
    (into []
          (filter (fn [{:keys [file-id] :as commit}]
                    (or (contains? @started file-id)
                        (when (pred commit)
                          (vswap! started conj file-id)
                          true))))
          commits)))

(defn- reached-saved-commits
  "The `saved` commits a rollback of `groups` undoes: per file, from the
  first one whose undo group is reached to the last. The groups of those
  commits are reached too, so it repeats until nothing changes. Returns the
  commits and the groups reached."
  [groups saved]
  (let [commits (from-first-per-file #(contains? groups (:undo-group %)) saved)
        groups' (into groups (keep :undo-group) commits)]
    (if (= groups groups')
      [commits groups]
      (recur groups' saved))))

(defn keep-saved-commits
  "Keeps the saved commits, `entry`'s included, that a rollback could undo:
  per file, from the first one whose undo group a pending commit shares, or
  one of a kept commit, to the last."
  [pstate {:keys [commits] :as entry}]
  (let [groups (into #{}
                     (keep :undo-group)
                     (mapcat #(pending-commits pstate %) (pending-files pstate)))
        saved  (concat (:saved pstate) (saved-commits entry commits))]
    (assoc pstate :saved (first (reached-saved-commits groups saved)))))

(defn- reverted-commits
  "Pending commits to revert per file: from the first one that is rejected
  in `file-id`, or in an undo group of `groups`, to the last."
  [pending file-id rejected kept groups]
  (let [reverted?
        (fn [fid {:keys [id undo-group]}]
          (and (not (contains? kept id))
               (or (and (= fid file-id) (contains? rejected id))
                   (contains? groups undo-group))))

        from-first-reverted
        (fn [[fid commits]]
          (when-let [i (d/index-of-pred commits (partial reverted? fid))]
            [fid (subvec commits i)]))]
    (into {} (keep from-first-reverted) pending)))

(defn- get-rollback-steps
  [pstate files fid pending reverted]
  (let [since   (:remote-seq (first pending) 0)
        history (filterv #(> (:seq %) since) (get-in pstate [:remote-changes fid]))
        steps   (mapv :changes history)
        plan    {:separate-steps true :reverted reverted}]
    ;; Never reapply a creation, resolved result or token intent over the
    ;; already installed rows. With proven inverses we can remove just
    ;; the rejected suffix, leaving both the rows and the prefix intact.
    (if (or (some replay/needs-pending-proof? steps)
            (some #(not-every? (fn [change] (= :mod-obj (:type change))) %) steps)
            (some #(or (replay/needs-pending-proof? (:redo-changes %))
                       (replay/needs-pending-proof? (:undo-changes %))) pending))
      (let [data    (get-in files [fid :data])
            base-id (get-in pstate [:file-order fid :base-id])]
        (if (replay/safe-optimistic-undo? data pending history base-id)
          (assoc plan :undo reverted :remote-steps [] :redo [])
          plan))
      (assoc plan
             :undo pending
             :remote-steps steps
             :redo (subvec pending 0 (- (count pending) (count reverted)))))))

(defn rollback-plan
  "How to roll back the save of `entry` that came back `rejected`. Whole
  undo groups are reverted, across files and saves.

  Pass the live `:files` map in the rejection options to prove local
  rollback across installed results. Each file plan preserves commit and
  row boundaries for rebase-commits. Files in `:reconcile` must be reloaded
  instead of applying that local rebase.

   Reach later saved commits of the same file and their undo groups, since
   they may depend on the changes being undone. Put reached saved commits
   in `:compensate` when safe, or `:kept-saved` if undo is uncertain or
   the file needs reconciliation. `repair-vern` identifies a pending repair
   that makes compensation unsafe. `:undo-index` identifies the history
   boundary before the oldest undo or redo commit this plan reverts, if any."
  [pstate {:keys [id file-id] :as entry}
   {:keys [commit-ids accepted-no-effect uncertain preview-file-id repair-vern files]}]
  (let [commits   (:commits (get-in pstate [:index id] entry))
        rejected  (set commit-ids)
        accepted  (into [] (remove #(contains? rejected (:id %))) commits)
        kept      (into #{} (map :id) accepted)
        pending   (into {} (map (juxt identity #(pending-commits pstate %))) (pending-files pstate))
        ;; Keep the accepted prefix in the local chain until settlement,
        ;; but only an actual write can be reached as a saved compensation.
        saved     (cond-> (vec (:saved pstate))
                    (not accepted-no-effect) (into (saved-commits entry accepted)))

        [reverted reached groups]
        (loop [groups #{}]
          (let [reverted           (reverted-commits pending file-id rejected kept groups)
                [reached groups']  (reached-saved-commits groups saved)
                groups''           (into groups' (comp (mapcat val) (keep :undo-group)) reverted)]
            (if (= groups groups'')
              [reverted reached groups]
              (recur groups''))))

        plans            (d/mapm (fn [fid commits]
                                   (get-rollback-steps pstate files fid (get pending fid) commits))
                                 reverted)
        uncertain-groups (into #{}
                               (comp (filter :undo-uncertain) (keep :undo-group))
                               (concat saved (mapcat val pending)))

        {kept-saved true candidates false}
        (group-by #(boolean (or uncertain
                                (:undo-uncertain %)
                                (contains? uncertain-groups (:undo-group %))
                                (and (some? repair-vern) (of-version? file-id repair-vern %))))
                  reached)

        reconcile
        (cond-> (into (into #{} (map :file-id) kept-saved)
                      (filter #(or (nil? (:undo (get plans %)))
                                   (some :undo-uncertain (get pending %))))
                      (keys reverted))
          (or (contains? reverted preview-file-id)
              (some #(= preview-file-id (:file-id %)) candidates))
          (conj preview-file-id)

          uncertain (conj file-id))

        ;; A compensation needs a reliable base even when its own group
        ;; wasn't marked. Never apply it in a file we are about to read.
        {also-kept true compensate false}
        (group-by #(contains? reconcile (:file-id %)) candidates)
        cursor (some #(when (some? (:undo-index %)) %) (concat compensate (mapcat val reverted)))]

    {:files      plans
     :compensate (or compensate [])
     :kept-saved (into (or kept-saved []) also-kept)
     :reconcile  reconcile
     :groups     groups
     ;; Compensated commits are older than pending ones. Kept commits
     ;; need no index rewind, since their effects stay.
     :undo-index (:undo-index cursor)
     :undo-boundary (:undo-boundary cursor)}))

(defn release-plan
  "How to roll back every pending commit of `file-id`, as if the server had
  rejected them all, together with the rest of their undo groups. Like
  `rollback-plan`, it includes later saved commits that may depend on them."
  ([pstate file-id] (release-plan pstate file-id nil))
  ([pstate file-id preview-file-id] (release-plan pstate file-id preview-file-id nil))
  ([pstate file-id preview-file-id files]
   (rollback-plan pstate
                  {:file-id file-id :commits []}
                  {:commit-ids (map :id (pending-commits pstate file-id))
                   :files files
                   :preview-file-id preview-file-id})))

(defn rollback-summary
  "Counts reverted commits and their files; counts any kept saved commits
  separately."
  [{:keys [files compensate kept-saved]}]
  (cond-> {:reverted (+ (transduce (map (comp count :reverted val)) + files)
                        (count compensate))
           :files    (count (into (set (keys files)) (map :file-id) compensate))}
    (seq kept-saved)
    (assoc :kept-saved (count kept-saved))))

(def ^:private page-change-types
  "Changes whose `:id` is a page id."
  #{:add-page :mod-page :del-page :mov-page})

(def ^:private shape-change-types
  "Changes whose `:id` is a shape id."
  #{:add-obj :mod-obj :del-obj :fix-obj})

(defn- change-page-id
  [{:keys [type] :as change}]
  (if (contains? page-change-types type)
    (:id change)
    (:page-id change)))

(defn- change-shape-ids
  "Ids of the page shapes `change` touches; none for component shapes."
  [{:keys [type page-id] :as change}]
  (when (some? page-id)
    (cond
      (contains? shape-change-types type)
      [(:id change)]

      (contains? #{:mov-objects :reorder-children} type)
      (:shapes change))))

(defn rollback-targets
  "The files and undo groups `plan` reverts, and the pages, page shapes
  and comment thread positions their changes touch."
  [{:keys [files compensate]}]
  (let [commits (into (vec compensate) (mapcat (comp :reverted val)) files)
        changes (into [] (mapcat :redo-changes) commits)]
    {:file-ids           (into (set (keys files)) (map :file-id) compensate)
     :undo-groups        (into #{} (keep :undo-group) commits)
     :page-ids           (into #{} (keep change-page-id) changes)
     :shape-ids          (into #{} (mapcat change-shape-ids) changes)
     :comment-thread-ids (into #{}
                               (comp (filter #(= :set-comment-thread-position (:type %)))
                                     (map :comment-thread-id))
                               changes)}))

(defn- drop-commits
  "Removes the commits in `ids` from the queue and the buffer; an entry left
  empty leaves the queue."
  [pstate ids]
  (let [dropped? (comp ids :id)
        trim     (fn [id]
                   [id (update (get-in pstate [:index id]) :commits
                               #(into [] (remove dropped?) %))])
        trimmed  (into {}
                       (comp (filter #(some dropped? (get-in pstate [:index % :commits])))
                             (map trim))
                       (:queue pstate))
        emptied  (into #{} (comp (filter (comp empty? :commits val)) (map key)) trimmed)]
    (-> pstate
        (update :queue #(into (empty %) (remove emptied) %))
        (update :index #(apply dissoc (merge % trimmed) emptied))
        (update :buffer #(into [] (remove dropped?) %)))))

(defn without-rolled-back
  "Removes reverted pending commits and forgets the saved commits of those
  groups, compensated or not. The in-flight `entry` keeps only the commits
  that stay saved."
  [pstate {:keys [id file-id commits]} {:keys [files compensate kept-saved]}]
  (let [head        (into #{} (map :id) commits)
        reverted    (into #{} (comp (mapcat (comp :reverted val)) (map :id)) files)
        compensated (into #{} (map :id) compensate)
        forgotten   (into compensated (map :id) kept-saved)
        unsaved     (into reverted compensated)]
    (as-> pstate $
      (drop-commits $ (into #{} (remove head) reverted))
      (d/update-in-when $ [:index id :commits]
                        (fn [commits]
                          (into [] (remove (comp unsaved :id)) commits)))
      (update $ :saved (fn [saved] (into [] (remove (comp forgotten :id)) saved)))
      ;; The accepted prefix may still need proof before its effective
      ;; result is installed. Keep its history until the head settles.
      (reduce prune-remote-changes $ (conj (set (keys files)) file-id)))))

(defn compensation-changes
  "Changes that undo the saved `commits` of one file, newest first."
  [commits]
  {:redo-changes (into [] (mapcat :undo-changes) (reverse commits))
   :undo-changes (into [] (mapcat :redo-changes) commits)})
