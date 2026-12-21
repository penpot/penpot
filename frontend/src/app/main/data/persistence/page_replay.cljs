;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.persistence.page-replay
  "The confirmed base and speculative projection of a file with pending
  guarded page changes. A speculative no-op has nothing to rewind."
  (:require
   [app.common.data :as d]
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as-alias pcb]
   [app.common.types.shape-tree :as ctst]))

(defn guarded?
  [{:keys [type if-absent]}]
  (or (#{:del-page :mov-page} type)
      (and (= :add-page type) if-absent)))

(defn pair-id
  [change]
  (::pcb/page-delete-id (meta change)))

(defn applied-revision
  [previous vern revn]
  {:vern vern
   :revn (if (= vern (:vern previous))
           (max revn (or (:revn previous) 0))
           revn)})

(defn- inverse-key
  [{:keys [id page type] :as change}]
  (or (pair-id change)
      (case type
        :mov-page [type id]
        :del-page [::delete id]
        :add-page (when (:if-absent change) [::delete (or id (:id page))])
        nil)))

(defn- omit
  "Remove specific redo positions and their corresponding inverses."
  [{:keys [redo-changes undo-changes] :as commit} omitted]
  (if (empty? omitted)
    commit
    (let [positions (keep-indexed (fn [pos change]
                                    (when-let [k (inverse-key change)]
                                      [k (contains? omitted pos)]))
                                  redo-changes)
          by-key    (d/update-vals (group-by first positions) rseq)
          [undo _]  (reduce (fn [[kept positions] change]
                              (let [key (inverse-key change)
                                    [[_ omitted?] & remaining] (get positions key)]
                                [(cond-> kept (not omitted?) (conj change))
                                 (assoc positions key remaining)]))
                            [[] by-key] undo-changes)]
      (assoc commit
             :redo-changes (into [] (keep-indexed #(when-not (contains? omitted %1) %2)) redo-changes)
             :undo-changes undo))))

(defn reconcile
  "Match a complete effective row against the accepted prefix of its
  request. Only guarded no-ops can be missing. Equal occurrences are
  interchangeable until an effective change can alter the guard again."
  [commits effective]
  (let [sent (for [{:keys [id redo-changes]} commits
                   [pos change] (map-indexed vector redo-changes)]
               [id pos change])]
    (loop [sent (seq sent), effective (seq effective), omitted {}, pairs #{}]
      (if-let [[id pos change] (first sent)]
        (let [pair  (pair-id change)
              pairs (disj pairs pair)]
          (cond
            (= (first effective) change)
            (recur (next sent) (next effective) omitted pairs)

            (guarded? change)
            (recur (next sent) effective (update omitted id (fnil conj #{}) pos)
                   (cond-> pairs
                     (and pair (= :del-page (:type change))) (conj pair)))

            :else nil))
        (when-not effective
          {:commits (mapv #(omit % (get omitted (:id %))) commits)
           :pairs pairs})))))

(defn without-dependent-restores
  "Trim the first unsent inverse of each omitted deletion. A subsequent
  delete of the same pair (redo) is a different occurrence."
  [pairs {:keys [redo-changes] :as commit}]
  (if (empty? pairs)
    [pairs commit]
    (let [[pairs omitted]
          (reduce-kv (fn [[pairs omitted] pos {:keys [type] :as change}]
                       (let [pair (pair-id change)]
                         (if (contains? pairs pair)
                           [(disj pairs pair)
                            (cond-> omitted (= :add-page type) (conj pos))]
                           [pairs omitted])))
                     [pairs #{}] redo-changes)]
      [pairs (omit commit omitted)])))

(defn- with-object-indices
  [data changes]
  (reduce ctst/update-object-indices data (into #{} (keep :page-id) changes)))

(defn- apply-batch
  [data changes]
  (with-object-indices (cpc/process-changes data changes false) changes))

(defn start
  [data revn vern pending remote]
  ;; Only untracked commits precede the first guarded change. Their
  ;; inverses can overwrite peer edits that landed after the pending
  ;; commits were built, just as in an ordinary rejection rollback.
  {:data (reduce apply-batch
                 (apply-batch data (into [] (mapcat :undo-changes) (rseq pending)))
                 (sequence (comp (filter #(> (:seq %) (:remote-seq (first pending) 0)))
                                 (map :changes))
                           (when (seq pending) remote)))
   :revn (or revn 0)
   :vern vern
   :rows (sorted-map)})

(defn with-rows
  "Insert rows by revision. Keep a gap speculative until it is filled."
  [{:keys [revn] :as base} rows]
  (loop [{:keys [data revn rows] :as base}
         (update base :rows into (keep #(when (> (:revn %) revn) [(:revn %) (:changes %)])) rows)]
    (if-let [changes (get rows (inc revn))]
      (recur (assoc base
                    :data (apply-batch data changes)
                    :revn (inc revn)
                    :rows (dissoc rows (inc revn))))
      base)))

(defn project
  "Reapply pending changes without using an inverse of a skipped change.
  A pending restore uses what its own deletion took out on this pass."
  [{:keys [data rows]} pending]
  (let [data    (reduce apply-batch data (vals rows))
        changes (into [] (mapcat :redo-changes) pending)
        removed (volatile! {})
        prepare (fn [data {:keys [type id] :as change}]
                  (if-let [pair (pair-id change)]
                    (case type
                      :del-page
                      (let [page (get-in data [:pages-index id])]
                        (vswap! removed assoc pair (assoc page :index (d/index-of (:pages data) id)))
                        change)

                      :add-page
                      (let [capture (get @removed pair)]
                        (vswap! removed dissoc pair)
                        (cond
                          (= ::omitted capture) nil
                          (some? capture) (assoc change :page capture)
                          :else change))

                      change)
                    change))
        skipped (fn [pos]
                  (let [change (nth changes pos)]
                    (when-let [pair (and (= :del-page (:type change)) (pair-id change))]
                      (vswap! removed assoc pair ::omitted))))]
    (with-object-indices (cpc/process-changes data changes false skipped prepare) changes)))
