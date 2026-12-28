;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.persistence.replay
  "Prove when peer changes can be applied without undoing and replaying pending
  local edits. The shortcut handles only ordinary leaf renames; callers still
  check ordering and choose whether to rebase or reconcile."
  (:require
   [app.common.uuid :as uuid]))

(defn- ordinary-leaf?
  "Check that a shape has a complete chain of parents to the page root,
  without cycles, missing membership, or component markers. The caller checks
  that the target has no children."
  [objects id]
  (loop [id id, seen #{}]
    (when-let [shape (get objects id)]
      (and (= id (:id shape))
           (not (contains? seen id))
           (not-any? #(some? (get shape %))
                     [:component-id :component-file :component-root :shape-ref :main-instance])
           (or (= id uuid/zero)
               (let [parent-id (:parent-id shape)]
                 (and (some #{id} (:shapes (get objects parent-id)))
                      (recur parent-id (conj seen id)))))))))

(defn- get-name-set
  "Find the first :set operation, if any. The caller checks that it writes
  :name."
  [operations]
  (some #(when (= :set (:type %)) %) operations))

(defn get-rename-target
  "Return [page-id shape-id] for an ordinary page leaf rename, or nil if the
  change does not qualify. An undo can also clear :touched when it was absent
  from the base shape."
  [data {:keys [type page-id id component-id operations]} undo?]
  (let [op      (get-name-set operations)
        objects (get-in data [:pages-index page-id :objects])
        shape   (get objects id)]
    (when (and (= type :mod-obj)
               (uuid? page-id)
               (nil? component-id)
               (uuid? id) (not= uuid/zero id)
               (= :set (:type op)) (= :name (:attr op)) (string? (:val op))
               (or (= 1 (count operations))
                   (and undo? (= 2 (count operations))
                        (some #{{:type :set-touched :touched nil}} operations)
                        (not (contains? shape :touched))))
               (empty? (:shapes shape))
               (ordinary-leaf? objects id))
      [page-id id])))

(defn- get-renames
  "Index rename values by [page-id shape-id]. Return nil for an unsupported
  change or a repeated target; each target must have exactly one value in this
  batch."
  [data changes undo?]
  (reduce (fn [renames change]
            (let [target (get-rename-target data change undo?)]
              (if (and target (not (contains? renames target)))
                (assoc renames target (:val (get-name-set (:operations change))))
                (reduced nil))))
          {} changes))

(defn capture
  "Return the targets of a local commit when its redo and undo rename the same
  leaves and the undo restores their names from the pre-commit data.
  Return nil if the inverse cannot be proved."
  [data {:keys [redo-changes undo-changes]}]
  (when-let [redo (not-empty (get-renames data redo-changes false))]
    (let [undo (get-renames data undo-changes true)]
      (when (and (= (set (keys redo)) (set (keys undo)))
                 (every? (fn [[[page-id id] name]]
                           (= name (get-in data [:pages-index page-id :objects id :name])))
                         undo))
        (set (keys redo))))))

(defn safe-pending?
  "Check that every pending commit has a proved inverse on this base, and
  that the incoming changes and relevant peer history are ordinary renames
  that do not touch its targets. An uncertain undo or a compensation rules
  out the shortcut."
  [data pending changes remote-history base-id]
  (let [targets (into #{} (mapcat :replay-targets) pending)
        independent? (fn [targets changes]
                       (every? (fn [change]
                                 (when-let [target (get-rename-target data change false)]
                                   (not (contains? targets target))))
                               changes))]
    (or (empty? pending)
        (and (every? (fn [{:keys [replay-base replay-targets undo-uncertain compensation]}]
                       (and (= base-id replay-base)
                            (seq replay-targets)
                            (not (or undo-uncertain compensation))))
                     pending)
             (independent? targets changes)
             (every? (fn [{:keys [remote-seq replay-targets]}]
                       (every? (fn [{:keys [seq changes]}]
                                 (or (<= seq remote-seq) (independent? replay-targets changes)))
                               remote-history))
                     pending)))))

(defn separate-pages?
  "Check that the incoming changes and recorded pending targets share no page.
  This is only a page-level check; callers must also prove the ordinary rename
  replay."
  [pending changes]
  (and (seq pending)
       (seq changes)
       (let [remote-pages (into #{} (map :page-id) changes)]
         (not-any? #(contains? remote-pages (first %)) (mapcat :replay-targets pending)))))
