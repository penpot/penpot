;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.persistence.replay
  "Prove when peer changes can be applied without undoing and replaying pending
  local edits. Keep the ordinary rename shortcut separate from resolved
  effects and token assignment patches. Callers still check ordering and file context."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.types.component :as ctk]
   [app.common.types.token :as cto]
   [app.common.uuid :as uuid]))

(defn needs-pending-proof?
  "Resolved effects and token patches need field-level proof before a rebase."
  [changes]
  (boolean
   (some (fn [{:keys [type operations] :as change}]
           (or (cpc/resolved-change? change)
               (and (= :mod-obj type)
                    (some #(= :patch-applied-tokens (:type %)) operations))))
         changes)))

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

;; These leaf attributes have exact set/remove semantics. In particular,
;; no typography exclusions, parent links, geometry or whole token maps.
(def ^:private attributes
  #{:name :fills :strokes :opacity :r1 :r2 :r3 :r4})

(defn- get-token-writes
  [page id {:keys [empty] :as patch}]
  (let [writes (merge (zipmap (:remove patch) (repeat nil)) (:set patch))]
    (when (and (or (nil? empty) (= :absent empty))
               (every? #(attributes (cto/token-attr->shape-attr %)) (keys writes)))
      (into {} (map (fn [[k v]] [[page id :applied-tokens k] v])) writes))))

(defn- get-object-writes
  "Only a builder's empty touched restore is inert on an ordinary leaf
  without overrides. Never accept a standalone touched restore."
  [{:keys [type page-id component-id id operations]} undo?]
  (when (and (= :mod-obj type) (uuid? page-id) (nil? component-id)
             (uuid? id) (not= uuid/zero id))
    (not-empty
     (reduce
      (fn [writes {:keys [type attr val] :as op}]
        (cond
          (and (= :set type) (attributes attr))
          (assoc writes [page-id id attr] val)

          (= :patch-applied-tokens type)
          (if-let [tokens (get-token-writes page-id id op)]
            (into writes tokens)
            (reduced nil))

          (and undo? (= op {:type :set-touched :touched nil})) writes
          :else (reduced nil)))
      {} operations))))

(defn- get-writes
  "Index the last write to each field, or reject the entire commit."
  [changes undo?]
  (reduce (fn [acc change]
            (if-let [writes (get-object-writes change undo?)]
              (into acc writes)
              (reduced nil)))
          {} changes))

(defn- matches-field?
  "Check the old values at capture and the optimistic values at install.
  A nil write removes a key, so a present nil is not a valid inverse.
  Concrete edits can clear :token-values; token removal must also restore
  the exact presence of :applied-tokens."
  [data [page id attr token] v]
  (let [objects (get-in data [:pages-index page :objects])
        shape   (get objects id)
        tokens  (:applied-tokens shape)
        record  (if token tokens shape)
        key     (or token attr)]
    (and (empty? (:shapes shape))
         (ordinary-leaf? objects id)
         (not (contains? shape :touched))
         (or (not token) (not (contains? shape :applied-tokens)) (seq tokens))
         (or token (= attr :name) (not (contains? shape :token-values)) (= {} (:token-values shape)))
         (if (nil? v) (not (contains? record key)) (= v (get record key))))))

(defn- get-group
  [[page id attr token]]
  [page id (ctk/resolve-sync-group nil (if token (cto/token-attr->shape-attr token) attr))])

(defn history-base
  "Compare a full read to the captured fields before pending edits. If
  the provisional value already matches a peer write, equality cannot
  protect an inverse without evidence of the predecessor. This view is
  for reviewing history only, never for rollback or installation."
  [data pending]
  (reduce
   (fn [{:keys [data] :as result} {:keys [replay-proof redo-changes]}]
     (let [{:keys [before after]} replay-proof]
       (if (and (seq before) (every? (fn [[field v]] (matches-field? data field v)) after))
         (assoc result :data
                (reduce-kv
                 (fn [data [page id attr token] value]
                   (let [path (cond-> [:pages-index page :objects id] token (conj attr))
                         key  (or token attr)]
                     (if (nil? value)
                       (update-in data path dissoc key)
                       (assoc-in data (conj path key) value))))
                 data before))
         (update result :unproved into redo-changes))))
   {:data data :unproved []} (reverse pending)))

(defn capture-proof
  "Capture only fields whose complete undo agrees with the pre-commit
  file. Do not feed non-rename targets to the ordinary replay shortcut."
  [{:keys [data migrations]} {:keys [redo-changes undo-changes] :as commit} base-id]
  (let [targets (capture data commit)
        redo    (not-empty (get-writes redo-changes false))
        undo    (when redo (get-writes undo-changes true))]
    (cond-> {:replay-base base-id}
      targets (assoc :replay-targets targets)
      (and redo (= (set (keys redo)) (set (keys undo)))
           (every? (fn [[field v]] (matches-field? data field v)) undo))
      (assoc :replay-proof {:before undo :after redo
                            :groups (into #{} (map get-group) (keys redo))
                            :migrations (vec migrations)}))))

(defn- compatible-write?
  "Check known leaf, page and migration effects against a captured write.
  Ordered replay drops sync-group conflicts but not page dependencies."
  [{:keys [before groups migrations]} {:keys [type op page-id id tokens section] :as change}]
  (case type
    :patch-file-context
    (= change {:type :patch-file-context
               :migrations (conj migrations "0031-migrate-stroke-width-token-attr")})

    :patch-data
    (and (= #{:type :set} (set (keys change)))
         (= [:pages] (keys (:set change)))
         (every? (fn [[page]] (some #{page} (get-in change [:set :pages]))) (keys before)))

    :patch-entry
    (cond
      (= :pages-index section)
      (and (uuid? id) (not-any? #(= id (first %)) (keys before)))

      (and (uuid? page-id) (not-any? #(= page-id (first %)) (keys before)))
      true

      :else
      (let [attrs  (concat (keys (:set change)) (:remove change))
            writes (get-token-writes page-id id tokens)]
        (and (= :modify op)
             (uuid? page-id) (uuid? id) (not= uuid/zero id)
             (not (contains? change :component-id))
             (not (contains? change :section))
             (every? attributes attrs)
             writes
             (not-any? (comp groups get-group) (keys writes))
             (not-any? #(groups (get-group [page-id id %])) attrs))))

    :mod-obj
    (when-let [writes (get-object-writes change false)]
      (not-any? (comp groups get-group) (keys writes)))

    false))

(defn safe-resolved-pending?
  "Prove independence against each commit's own history and the incoming
  changes. Check the visible values newest first: a later local write
  can mask an earlier one, but its captured undo must bridge the two."
  [data pending changes remote-history base-id]
  (loop [commits (reverse pending), restored {}]
    (if-let [{:keys [replay-base replay-proof remote-seq undo-uncertain compensation
                     undo-changes redo-changes]} (first commits)]
      (let [{:keys [before after]} replay-proof
            safe? (partial compatible-write? replay-proof)]
        (and (some? base-id) (= base-id replay-base) (not (empty? after))
             (integer? remote-seq) (not (or undo-uncertain compensation))
             (= before (get-writes undo-changes true))
             (= after (get-writes redo-changes false))
             (every? safe? changes)
             (every? (fn [{:keys [seq changes]}]
                       (and (integer? seq)
                            (or (<= seq remote-seq) (every? safe? changes))))
                     remote-history)
             (every? (fn [[field v]]
                       (if (contains? restored field)
                         (= (get restored field) v)
                         (matches-field? data field v)))
                     after)
             (recur (next commits) (merge restored before))))
      true)))

(defn safe-optimistic-undo?
  "True when undoing the pending suffix restores the proven predecessor
  without replaying any installed peer row."
  [data pending remote-history base-id]
  (safe-resolved-pending? data pending [] remote-history base-id))

(defn pending-strategy
  "Overlapping leaf writes need ordered undo, peer rows, then local redo.
  This proof is for the current installation only: the next attempt must
  check those peer rows as history before reusing any inverse."
  [data pending changes remote-history base-id]
  (cond
    (safe-resolved-pending? data pending changes remote-history base-id)
    :independent

    (and (safe-optimistic-undo? data pending remote-history base-id)
         (every? (fn [{:keys [replay-proof]}]
                   (every? (partial compatible-write? (assoc replay-proof :groups #{})) changes))
                 pending))
    :ordered))
