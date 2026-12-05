;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.common.files.branch-merge
  "Three-way, entity-level merge/diff engine for file branching.

  `compute-merge` takes the file `:data` of the merge base, the source
  and the branch and returns a serializable summary of what the branch
  changes relative to the source, plus the set of conflicting entities. It never
  mutates the blob. `compute-changes` translates the same comparison
  into `changes` for an actual merge or update, resolved conflicts
  included. It covers every kind `compute-merge` reports, token kinds
  included, except the residual page attrs (`:page-attrs`), which
  `unsupported-kinds` reports so the caller refuses them.

  Direction `:branch->source` (merge/compare) treats the source as `theirs`
  and the branch as `ours`; `:source->branch` (update from the source) swaps
  them. The reported payload names the DOCUMENTS either way (see
  `compute-merge`)."
  (:require
   [app.common.data :as d]
   [app.common.files.changes :as cfc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.helpers :as cfh]
   [app.common.files.tokens :as cfo]
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.libraries :as cll]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.file :as ctf]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape.layout :as ctl]
   [app.common.types.token :as ctt]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [clojure.set :as set]
   [clojure.string :as str]))

;; --- Tree-shape policies ---
;;
;; Three tree-shape cases have more than one defensible merge. The engine
;; reads the choice from `*policies*`; the backend binds it from
;; `backend/resources/app/branch-merge-policies.edn` around every compare,
;; merge and update.

(def default-policies
  "Policy chosen for each tree-shape case when none is configured."
  {:same-parent-reorder              :merge
   :addition-under-deleted-parent    :conflict
   :container-delete-over-target-edits :conflict})

(def policy-values
  "Allowed alternatives per policy key.

  `:same-parent-reorder`: one side reorders the children of a parent both
  sides keep.
    `:merge`  detected, reported as a `:shapes` attr on the parent and
              applied as `:mov-objects`; both sides reordering it
              differently is a conflict on the parent.
    `:refuse` reported as an `:unsupported` `:shape-order` entry naming
              the parent, so the merge or update refuses.
    `:ignore` invisible and lost (the behaviour before the policy).

  `:addition-under-deleted-parent`: the target deleted container P and the
  source added a shape inside it, or moved a shape the target keeps into
  it (see `moves-into-deleted`).
    `:conflict` a `:modify-delete` conflict on P (see `three-way-entities`).
    `:refuse`   reported as an `:unsupported` `:shape-orphan` entry naming
                P.
    `:reparent-to-ancestor` the addition lands under the nearest ancestor
                the target still has.
    `:page-root` the addition lands at the page root (the behaviour before
                the policy).

  `:container-delete-over-target-edits`: the source deleted container F while
  the target modified or added something in F's subtree.
    `:conflict` a `:delete-modify` conflict on F.
    `:expand`   only what the source deleted goes; the target's additions
                move to F's parent.
    `:cascade`  F goes with its whole subtree (the behaviour before the
                policy)."
  {:same-parent-reorder              #{:merge :refuse :ignore}
   :addition-under-deleted-parent    #{:conflict :refuse :reparent-to-ancestor :page-root}
   :container-delete-over-target-edits #{:conflict :expand :cascade}})

(def ^:dynamic *policies*
  "Effective policies; the engine reads only `(get *policies* k)`."
  default-policies)

(defn- policy
  [k]
  (get *policies* k (get default-policies k)))

(defn- entity-label
  [kind v]
  (or (:name v)
      (some-> (:id v) str)
      (name kind)))

(defn- shallow-attr-diff
  "Map of attr -> {:source v :branch v} for the keys whose values differ
  between the `theirs` and `ours` entity maps. Powers the
  \"property changes\" detail in the compare view. Returns `{}` for
  non-map entities (e.g. order/name tuples)."
  [theirs ours]
  (if (and (map? theirs) (map? ours))
    (let [ks (set/union (set (keys theirs)) (set (keys ours)))]
      (reduce (fn [acc k]
                (let [tv (get theirs k)
                      ov (get ours k)]
                  (if (= tv ov)
                    acc
                    (assoc acc k {:source tv :branch ov}))))
              {}
              ks))
    {}))

;; --- Per-property conflict resolution ---
;;
;; A resolution value for a conflicting entity is one of:
;;   :source          keep the source entirely
;;   :branch          take branch entirely
;;   {attr -> side}   per-property: choose :source or :branch for each
;;                    changed attribute independently
;; The per-attr map only applies to conflicts that carry `:changed-attrs`
;; (modify-modify / add-add). Structural conflicts (delete/modify, order,
;; presence, …) stay keyword-only.

(defn- attr-side
  "Resolved side (`:source`/`:branch`) for attribute `k` under resolution
  `res`. `:branch` keyword -> branch for every attr; a map -> its per-attr
  choice (defaulting to `:source`); anything else (`:source`, nil) -> source."
  [res k]
  (cond
    (= res :branch) :branch
    (map? res)      (if (= :branch (get res k)) :branch :source)
    :else           :source))

(defn- merge-attrs
  "Entity to apply for a per-attr resolution: start from the source (`t`)
  and overlay branch's value for each differing attr resolved to `:branch`.
  For `res = :branch` this equals `o`; for `:source`/nil it equals `t`.
  An attr the winning side does not carry is REMOVED (absent key — how the
  closed change schemas express removal) rather than assoc-ed nil."
  [t o res]
  (reduce (fn [acc [k {:keys [branch]}]]
            (if (= :branch (attr-side res k))
              (if (nil? branch)
                (dissoc acc k)
                (assoc acc k branch))
              acc))
          t
          (shallow-attr-diff t o)))

(defn conflict-resolved?
  "True when `res` fully resolves `conflict`. A keyword `:source`/`:branch`
  always resolves it; a per-attr map resolves it only when it carries a
  choice for every key in the conflict's `:changed-attrs` (and the
  conflict actually has changed-attrs)."
  [conflict res]
  (cond
    (contains? #{:source :branch} res) true
    (map? res) (let [attrs (keys (:changed-attrs conflict))]
                 (boolean (and (seq attrs)
                               (every? #(contains? res %) attrs))))
    :else false))

(def ^:private shape-ignored-attrs
  "Purely derived/structural shape attrs excluded from the shape diff
  CLASSIFICATION (and thus from the compare summary): children
  membership/order (`:shapes`, redundant with the child's own add/move),
  the sync flag (`:touched`) and geometry caches (`:selrect`, `:points`,
  recomputed from position/size). Containment (`:parent-id`/`:frame-id`)
  is deliberately NOT here: reparenting a layer into a board is a real,
  user-meaningful change worth surfacing.

  Classifying on stripped shapes is what prevents FALSE conflicts: both
  sides adding children to the same frame only differ on `:shapes`, and a
  library sync on the source only flips `:touched` — neither is a user change,
  so neither may turn a clean branch edit into a modify-modify/delete
  conflict. The merge still applies the real values: containment through
  add/del/move ops, geometry caches piggybacked on the geometry attrs
  (see `page-shape-changes`)."
  #{:shapes :touched :selrect :points})

(defn- strip-shapes
  "Remove `shape-ignored-attrs` from every shape of an `:objects` map, for
  diff classification purposes."
  [objects]
  (persistent!
   (reduce-kv (fn [acc id shape]
                (assoc! acc id (apply dissoc shape shape-ignored-attrs)))
              (transient {})
              (or objects {}))))

(defn- strip-nil-attrs
  "Drop keys whose value is `nil`, deeply, so that a key present with a
  `nil` value compares equal to an absent key.

  The three sides reach the comparison by different routes: the base is a
  stored snapshot, the source is its own saved data, and the branch is that base
  with its op log replayed over it. They do not always spell an unset
  attribute the same way: one side can carry a key like
  `:fill-color-ref-file` or `:typography-ref-file` with `nil` where another
  omits it, and the same asymmetry appears inside a text `:content`.
  Comparing the two forms as different makes an untouched entity look
  edited on one side, and when the other side really moved it the engine
  reports a false `:modify-modify` conflict — 368 of them on the
  design-system file's screenshots of the shape trees, before this
  existed. Absent and nil mean the same thing for a shape attribute, so
  the comparison should not see the difference."
  [v]
  (cond
    (map? v)
    (persistent!
     (reduce-kv (fn [acc k x]
                  (let [x' (strip-nil-attrs x)]
                    (if (nil? x')
                      acc
                      (assoc! acc k x'))))
                (transient {})
                v))

    (vector? v) (mapv strip-nil-attrs v)
    (set? v)    (into #{} (map strip-nil-attrs) v)
    :else       v))

(defn- shape-display-meta
  "Display-only metadata for a shape diff entry — its type and component
  nature — so the compare view can pick a type-accurate icon and label
  instead of a generic one."
  [shape]
  (when (map? shape)
    (cond-> {:shape-type (:type shape)}
      (ctk/main-instance? shape)            (assoc :component? true)
      (and (ctk/instance-head? shape)
           (not (ctk/main-instance? shape))) (assoc :component-copy? true)
      (ctk/is-variant? shape)               (assoc :variant? true)
      (= :bool (:type shape))               (assoc :bool-type (:bool-type shape))
      (:masked-group shape)                 (assoc :masked? true))))

(defn three-way-entities
  "Diff one indexed entity collection (id->value) across base/theirs/ours.

  Returns `{:changes [..] :conflicts [..]}` where changes are `ours`' net
  additions/modifications/deletions that apply cleanly to `theirs`, and
  conflicts are entities both sides diverged on.

  Entries label the two sides for the `:branch->source` roles: `:source`
  holds the `theirs` value and `:branch` the `ours` one. `compute-merge`
  renames them to the two documents before reporting them (see
  `doc-sides`), so a summary names the source's value `:source` and the
  branch's `:branch` in both
  directions.

  `ctx`: `{:kind <keyword> :page-id <optional uuid>}`. Optional display
  knobs (do NOT affect the actual merge, only this summary):
    `:ignore-ids`   ids skipped entirely (e.g. the page root frame);
    `:ignore-attrs` attr keys stripped from `:changed-attrs` (structural
                    noise like `:shapes` whose merge is driven by other ops);
    `:drop-empty-modified?` when a `:modified` entry's `:changed-attrs`
                    becomes empty after stripping, omit it altogether."
  [base theirs ours {:keys [kind ignore-ids ignore-attrs drop-empty-modified?] :as ctx}]
  (let [extras (dissoc ctx :kind :ignore-ids :ignore-attrs :drop-empty-modified?)
        attr-diff (fn [t o]
                    (let [d (shallow-attr-diff t o)]
                      (if (seq ignore-attrs) (apply dissoc d ignore-attrs) d)))
        ids (cond-> (set/union (set (keys base)) (set (keys theirs)) (set (keys ours)))
              (seq ignore-ids) (set/difference (set ignore-ids)))
        mk  (fn [status extra]
              (merge extra extras {:kind kind :status status}))]
    (reduce
     (fn [acc id]
       (let [b (strip-nil-attrs (get base id))
             t (strip-nil-attrs (get theirs id))
             o (strip-nil-attrs (get ours id))
             in-b? (contains? base id)
             in-t? (contains? theirs id)
             in-o? (contains? ours id)]
         (cond
           ;; --- deletions ---
           (and in-b? (not in-o?) (not in-t?))            ; deleted in both
           acc

           (and in-b? (not in-o?) (= b t))                ; deleted in branch, source intact
           (update acc :changes conj (mk :deleted {:id id :label (entity-label kind t)}))

           (and in-b? (not in-t?) (= b o))                ; deleted in source, branch intact
           acc

           (and in-b? (not in-o?) (not= b t))             ; delete (branch) / modify (source)
           (update acc :conflicts conj (mk :conflict {:id id :reason :delete-modify
                                                      :label (entity-label kind t)
                                                      :base b :source t :branch nil}))

           (and in-b? (not in-t?) (not= b o))             ; modify (branch) / delete (source)
           (update acc :conflicts conj (mk :conflict {:id id :reason :modify-delete
                                                      :label (entity-label kind o)
                                                      :base b :source nil :branch o}))

           ;; --- additions ---
           (and (not in-b?) in-o? (not in-t?))            ; new in branch
           (update acc :changes conj (mk :added {:id id :label (entity-label kind o)}))

           (and (not in-b?) in-t? (not in-o?))            ; new in source only
           acc

           (and (not in-b?) in-o? in-t? (= o t))          ; both added the same
           acc

           (and (not in-b?) in-o? in-t? (not= o t))       ; both added, different
           (update acc :conflicts conj (mk :conflict {:id id :reason :add-add
                                                      :label (entity-label kind o)
                                                      :changed-attrs (attr-diff t o)
                                                      :base nil :source t :branch o}))

           ;; --- present in all three ---
           (= o b)                                        ; branch didn't touch -> source wins
           acc

           (= t b)                                        ; source didn't touch, branch did
           (let [ca (attr-diff t o)]
             (if (and drop-empty-modified? (map? o) (empty? ca))
               acc
               (update acc :changes conj (mk :modified {:id id :label (entity-label kind o)
                                                        :changed-attrs ca}))))

           (= o t)                                        ; both reached the same value
           acc

           :else                                          ; both diverged differently
           (update acc :conflicts conj (mk :conflict {:id id :reason :modify-modify
                                                      :label (entity-label kind o)
                                                      :changed-attrs (attr-diff t o)
                                                      :base b :source t :branch o})))))
     {:changes [] :conflicts []}
     ids)))

(defn- merge-results
  [results]
  {:changes   (into [] (mapcat :changes) results)
   :conflicts (into [] (mapcat :conflicts) results)})

;; --- Component copies ---
;;
;; A copy's attributes follow its component through Penpot's component
;; sync unless the copy overrides them by hand, which the copy records as
;; a sync group in its `:touched` set (`app.common.types.component`). The
;; merge honours that per attribute of a copy both sides changed:
;;   - no side overrode it: it follows the merged component, so the
;;     target keeps its value and the sync run after the integration
;;     (`sync-copies`) sets it;
;;   - one side overrode it: that side's value wins;
;;   - both sides overrode it: a real conflict.
;; A copy's `:applied-tokens` follows the same rule one token attr (slot)
;; at a time, as Penpot's own sync does (`generate-update-tokens` in
;; `app.common.logic.libraries`): a slot follows the component unless
;; the sync group of the shape attr it drives is touched.
;; The sides are the comparison roles: `:source` is `theirs` (the target),
;; `:branch` is `ours` (the side merged in).

(def ^:private text-content-groups
  "The groups a text `:content` change marks on top of `:content-group`
  (`app.common.types.text/get-diff-type`)."
  #{:text-content-text :text-content-attribute :text-content-structure})

(defn- overrode?
  "True when `touched` holds the sync `group` of `attr` and `shape` moved
  the attr off its `base` value: the side overrode it by hand."
  [group touched base shape attr]
  (and (contains? touched group)
       (not= (get base attr) (get shape attr))))

(defn- token-slot-group
  "The sync group a copy marks touched when a token is applied by hand
  to its `token-attr` (`app.common.types.container/set-shape-attr`):
  the group of the shape attr the token drives, or `:content-group` for
  a token a text shape keeps in its content (the typography ones)."
  [type token-attr]
  (or (ctk/resolve-sync-group type (ctt/token-attr->shape-attr token-attr))
      (when (and (= :text type) (contains? ctt/attrs-in-text-content token-attr))
        :content-group)))

(defn- copy-reason
  "Why the copy rule took a side for an attr or token slot no more than
  one side overrode: `t?`/`o?` say whether the target/source did. Named
  in the comparison roles (`:source` = target), as the sides are."
  [t? o?]
  (cond o?    :override-branch
        t?    :override-source
        :else :follows-component))

(defn- token-slot-sides
  "The copy rule over the token attrs (slots) of `:applied-tokens` whose
  token differs between `st` and `so`. A side overrode a slot when the
  slot's group (`token-slot-group`) is in its `touched` set and its token
  moved off the base one. Returns `{:slots {token-attr side}
  :slot-reasons {token-attr reason} :open-slots #{token-attr}}`: the
  rule's side for each slot no more than one side overrode, why it took
  that side (`copy-reason`), and the slots both overrode or that drive
  no synced attr."
  [type sb st so tt ot]
  (let [base-tokens   (:applied-tokens sb)
        theirs-tokens (:applied-tokens st)
        ours-tokens   (:applied-tokens so)]
    (reduce
     (fn [acc slot]
       (let [group (token-slot-group type slot)
             base  (get base-tokens slot)
             t?    (and (some? group) (contains? tt group) (not= base (get theirs-tokens slot)))
             o?    (and (some? group) (contains? ot group) (not= base (get ours-tokens slot)))]
         (if (or (nil? group) (and t? o?))
           (update acc :open-slots conj slot)
           (-> acc
               (assoc-in [:slots slot] (if o? :branch :source))
               (assoc-in [:slot-reasons slot] (copy-reason t? o?))))))
     {:slots {} :slot-reasons {} :open-slots #{}}
     (sort-by name (filter #(not= (get theirs-tokens %) (get ours-tokens %))
                           (set/union (set (keys theirs-tokens)) (set (keys ours-tokens))))))))

(defn- copy-conflict-sides
  "How the copy rule settles a shape both sides changed differently, or
  nil when the shape is not such a copy. `sb`/`st`/`so` are the
  classification shapes (stripped, see `strip-shapes`) of the base,
  `theirs` and `ours`; `t`/`o` the full ones, which carry `:touched`.

  Returns `{:auto {attr side} :reasons {attr reason} :open #{attr}
  :slots {token-attr side} :slot-reasons {token-attr reason}
  :open-slots #{token-attr}}` over the attrs that differ between the two
  sides: `:auto` holds the side the rule picks for each sync attr no
  more than one side overrode (`:source` when none did), `:reasons` why
  (`copy-reason`), and `:open` the attrs left to the user, the ones both
  sides overrode and the ones outside every sync group.
  `:applied-tokens` is settled per slot (`token-slot-sides`): it is open
  while any slot is, the user's side then deciding the open slots only,
  and otherwise auto, on `:branch` when the source wins any slot."
  [sb st so t o]
  (when (and (some? sb) (some? st) (some? so)
             (ctk/in-component-copy? t)
             (ctk/in-component-copy? o)
             (not= sb st) (not= sb so))
    (let [sb (strip-nil-attrs sb)
          st (strip-nil-attrs st)
          so (strip-nil-attrs so)
          tt (set (:touched t))
          ot (set (:touched o))]
      (when (and (not= sb st) (not= sb so) (not= st so))
        (reduce-kv
         (fn [acc attr _]
           (if (= :applied-tokens attr)
             (let [{:keys [slots slot-reasons open-slots]} (token-slot-sides (:type so) sb st so tt ot)]
               (cond-> (assoc acc :slots slots :slot-reasons slot-reasons :open-slots open-slots)
                 (seq open-slots)
                 (update :open conj attr)

                 (empty? open-slots)
                 (assoc-in [:auto attr] (if (some #{:branch} (vals slots)) :branch :source))))
             (let [group (ctk/resolve-sync-group (:type so) attr)
                   t?    (and (some? group) (overrode? group tt sb st attr))
                   o?    (and (some? group) (overrode? group ot sb so attr))]
               (if (or (nil? group) (and t? o?))
                 (update acc :open conj attr)
                 (-> acc
                     (assoc-in [:auto attr] (if o? :branch :source))
                     (assoc-in [:reasons attr] (copy-reason t? o?)))))))
         {:auto {} :reasons {} :open #{} :slots {} :slot-reasons {} :open-slots #{}}
         (shallow-attr-diff st so))))))

(defn- settled-sides
  "The `:settled` map of a summary entry for a copy the rule settled
  (`sides`, see `copy-conflict-sides`): each attr and token slot the
  rule decided, with its side and reason, and what the user still
  decides. `:applied-tokens` is reported through its slots only, and
  is among `:open-attrs` exactly when some slot is open. Named in the
  comparison roles; `doc-sides` renames it."
  [{:keys [auto reasons open slots slot-reasons open-slots]}]
  {:attrs            (into {}
                           (keep (fn [[attr side]]
                                   (when (not= :applied-tokens attr)
                                     [attr {:side side :reason (get reasons attr)}])))
                           auto)
   :token-slots      (into {}
                           (map (fn [[slot side]]
                                  [slot {:side side :reason (get slot-reasons slot)}]))
                           slots)
   :open-attrs       open
   :open-token-slots open-slots})

(defn- settle-copy-conflicts
  "Apply the copy rule to the `:modify-modify` shape conflicts of one
  page's comparison `res`. A conflict whose attrs the rule settles
  entirely leaves `:conflicts`; it comes back as a `:modified` change
  over the attrs the source wins, if any, since the merge applies them,
  and as a `:settled` entry otherwise, which applies nothing and only
  shows what the rule decided. A conflict with open attrs stays, its
  `:changed-attrs` narrowed to them: the merge applies the settled ones
  whatever the user picks. Every entry the rule touched carries
  `:settled` (`settled-sides`)."
  [{:keys [conflicts] :as res} sbo sto soo to oo]
  (reduce
   (fn [acc {:keys [id reason changed-attrs] :as c}]
     (if-let [{:keys [auto open] :as sides}
              (when (= :modify-modify reason)
                (copy-conflict-sides (get sbo id) (get sto id) (get soo id)
                                     (get to id) (get oo id)))]
       (let [won     (into [] (keep (fn [[attr side]] (when (= :branch side) attr))) auto)
             settled (settled-sides sides)
             change  (fn [status attrs]
                       (-> c
                           (dissoc :reason :base :source :branch)
                           (assoc :status status
                                  :changed-attrs (select-keys changed-attrs attrs)
                                  :settled settled)))]
         (cond
           (seq open)
           (update acc :conflicts conj (assoc c
                                              :changed-attrs (select-keys changed-attrs open)
                                              :settled settled))

           (seq won)
           (update acc :changes conj (change :modified won))

           :else
           (update acc :changes conj (change :settled (keys changed-attrs)))))
       (update acc :conflicts conj c)))
   (assoc res :conflicts [])
   conflicts))

(defn- copy-resolution
  "The per-attr resolution of a copy the rule settled (`sides`, see
  `copy-conflict-sides`): the user's `res` over the open attrs, a side
  keyword standing for every one of them, and the rule's side for the
  rest. Token slots ride under `::token-slots` (`{token-attr side}`):
  the rule's side for the settled ones and the user's `:applied-tokens`
  side for the open ones; `:applied-tokens` itself is `:branch` exactly
  when some slot comes from the source, so the attr pass writes it."
  [{:keys [auto open slots open-slots]} res]
  (let [res (merge (cond
                     (keyword? res) (zipmap open (repeat res))
                     (map? res)     res
                     :else          {})
                   auto)]
    (if (or (seq slots) (seq open-slots))
      (let [user  (if (= :branch (get res :applied-tokens)) :branch :source)
            slots (merge (zipmap open-slots (repeat user)) slots)]
        (assoc res
               :applied-tokens (if (some #{:branch} (vals slots)) :branch :source)
               ::token-slots slots))
      res)))

(defn- merged-tokens
  "The `:applied-tokens` of the copy: the target's tokens `tt`, with each
  slot `slots` resolves to `:branch` taken from the source's `ot`."
  [tt ot slots]
  (not-empty
   (reduce-kv (fn [acc slot side]
                (if (= :branch side)
                  (if-some [token (get ot slot)]
                    (assoc acc slot token)
                    (dissoc acc slot))
                  acc))
              (or tt {})
              slots)))

(defn- attr-groups
  "The sync groups of the attrs `attrs` of a shape of `type`, with the
  groups a text `:content` change marks on top (see
  `text-content-groups`)."
  [type attrs]
  (into #{}
        (mapcat (fn [attr]
                  (when-let [group (ctk/resolve-sync-group type attr)]
                    (if (and (= :content attr) (= :text type))
                      (conj text-content-groups group)
                      [group]))))
        attrs))

(defn- merged-touched
  "The `:touched` set of a copy the merge writes over the target `t`
  from the source shape `o`, `b` the base one. A group whose values come
  from the source (`taken`) takes the source's marker, and one whose
  values stay the target's where the two differ (`kept`) the target's.
  Every other group holds values both sides agree on, and its marker
  merges three-way: the side that set or reset the override since the
  base wins. Without this, a value one side synced from its component
  and the other set by hand would lose the override, and the next sync
  would overwrite it."
  [b t o taken kept]
  (let [bt (set (:touched b))
        tt (set (:touched t))
        ot (set (:touched o))]
    (into #{}
          (filter (fn [group]
                    (cond
                      (contains? taken group) (contains? ot group)
                      (contains? kept group)  (contains? tt group)
                      (= (contains? bt group) (contains? tt group)) (contains? ot group)
                      :else (contains? tt group))))
          (set/union bt tt ot))))

(defn- copy-touched-ops
  "Operations that write the copy `t` from the source shape `o` without
  marking overrides the source does not have: every `:set` carries
  `:ignore-touched`, and one `:set-touched` gives the copy the merged
  sync groups (`merged-touched`, `b` the base shape). The groups taken
  from the source are those of the attrs the operations write and of
  the token slots `slots` takes from the source (see
  `copy-resolution`), every differing slot under `whole?`, when the
  source shape wins entirely. A plain `:set` on a copy marks the attr's
  group touched, which would freeze an attr the source merely synced
  from its component."
  [ops b t o whole? slots]
  (let [ops        (into []
                         (comp (remove #(= :touched (:attr %)))
                               (map #(assoc % :ignore-touched true)))
                         ops)
        type       (:type o)
        written    (into #{} (map :attr) ops)
        tt         (:applied-tokens t)
        ot         (:applied-tokens o)
        slot-side  (into {}
                         (comp (filter #(not= (get tt %) (get ot %)))
                               (map (fn [slot] [slot (if whole? :branch (get slots slot :source))])))
                         (set/union (set (keys tt)) (set (keys ot))))
        slot-groups (fn [side]
                      (into #{}
                            (keep (fn [[slot s]] (when (= side s) (token-slot-group type slot))))
                            slot-side))
        taken      (into (attr-groups type written) (slot-groups :branch))
        kept       (-> (attr-groups type (remove written (keys (shallow-attr-diff (strip-nil-attrs t)
                                                                                  (strip-nil-attrs o)))))
                       (into (slot-groups :source))
                       (set/difference taken))
        own        (set (:touched t))
        touched    (merged-touched b t o taken kept)]
    (cond-> ops
      (not= touched own)
      (conj {:type :set-touched :touched (not-empty touched)}))))

(defn- copy-touched-changes
  "`:mod-obj` changes that only set `:touched`, for the copies among
  `ids` the shape pass writes nothing on although `oo`'s shape set or
  reset an override since the base: one side synced from its component
  the value the other set by hand, so the values agree and no `:set`
  carries the marker. The copy takes the merged `:touched`
  (`copy-touched-ops`)."
  [bo to oo ids page-id]
  (into []
        (keep (fn [id]
                (let [b (get bo id) t (get to id) o (get oo id)]
                  (when (and (some? b) (some? t) (some? o)
                             (ctk/in-component-copy? t)
                             (not= (set (:touched b)) (set (:touched o))))
                    (when-let [ops (not-empty (copy-touched-ops [] b t o false nil))]
                      {:type :mod-obj :page-id page-id :id id :operations ops})))))
        ids))

(defn- presence-only
  "Keep only the existence-level results of a CONTENT-valued presence diff:
  added/deleted changes and delete conflicts. Content modifications of
  entities present on both sides are covered by the granular passes, so
  they are dropped here. Diffing presence over content (instead of `true`)
  is what turns \"one side deleted it, the other edited it\" into a proper
  delete conflict instead of a silent clean delete."
  [{:keys [changes conflicts]}]
  {:changes   (filterv #(contains? #{:added :deleted} (:status %)) changes)
   :conflicts (filterv #(contains? #{:delete-modify :modify-delete} (:reason %)) conflicts)})

(defn- page-meta
  "Page attrs mergeable via `:mod-page` (name/background/pixel-grid)."
  [page]
  (select-keys page [:name :background :pixel-grid-color :pixel-grid-opacity]))

(def ^:private clearable-page-meta
  "Page meta attrs the `:mod-page` schema expresses removal for with an
  explicit nil (`[:maybe ...]` slots: nil is what `mod-page` removes on)."
  [:background :pixel-grid-color :pixel-grid-opacity])

(defn- page-meta-clears
  "The `:mod-page` attrs for the winning meta map `m` of a page whose
  target meta is `t`: a clearable attr `m` lacks but `t` still carries is
  emitted as explicit nil — the value `mod-page` removes on (an absent key
  would leave the target's value in place)."
  [t m]
  (reduce (fn [acc k]
            (cond-> acc
              (and (not (contains? m k))
                   (contains? t k))
              (assoc k nil)))
          m
          clearable-page-meta))

(defn- page-extra
  "Residual page attrs that no pass handles — kept as `:page-attrs` to be
  refused (never silently dropped). Objects, name/background/grid, guides,
  flows, default-grids and plugin-data have their own passes; `:index` is
  derived from page order; comment-thread-positions deliberately stay on
  the branch (comments are not migrated, like Figma)."
  [page]
  (dissoc page :objects :id :name :background :pixel-grid-color :pixel-grid-opacity
          :guides :flows :default-grids :plugin-data
          :index :comment-thread-positions))

(defn- page-content
  "Normalized page value for the presence pass: the page without derived
  attrs (`:index`, comment positions — comments are not migrated) and with
  its shapes stripped of derived attrs, so only user-meaningful content
  can turn a page deletion into a delete conflict."
  [page]
  (some-> page
          (dissoc :index :comment-thread-positions)
          (update :objects strip-shapes)))

(defn- page-content-map
  [pages-index ids]
  (into {} (map (fn [id] [id (page-content (get pages-index id))])) ids))

(defn- slim-page
  "Compact page summary for conflict payloads (a full page embeds every
  shape three times over the wire)."
  [page]
  (when page
    {:id (:id page) :name (:name page) :shapes (count (:objects page))}))

(defn- slim-conflict-sides
  [slim-fn conflicts]
  (mapv (fn [c] (-> c (update :base slim-fn) (update :source slim-fn) (update :branch slim-fn)))
        conflicts))

(defn- flatten-plugin-data
  "{namespace {key value}} -> {[namespace key] value} for diffing."
  [pd]
  (persistent!
   (reduce-kv (fn [acc ns kvs]
                (reduce-kv (fn [acc k v] (assoc! acc [ns k] v)) acc kvs))
              (transient {})
              (or pd {}))))

(defn- file-options
  "File options the merge carries, keyed by option name. An unset base
  font size reads as the default, so a side that never set it does not
  differ from a side that set the default explicitly."
  [data]
  {:base-font-size (ctf/get-base-font-size data)})

(defn- set-option-change
  "Change op that sets file option `option` to `value`."
  [option value]
  (case option
    :base-font-size {:type :set-base-font-size :base-font-size value}))

(defn- tokens-source
  "The file's tokens source as the merge compares it, keyed by
  `:tokens-source`: the RAW `:tokens-source` value, nil meaning the file
  itself. A value naming one of `self-ids` (the `:id`s of the compared
  documents, all ids of the same logical file) also reads as nil, so a
  side that names itself explicitly does not differ from one that leaves
  the attribute out. The effective source is not compared: it falls back
  to the document's own `:id`, and that differs between a branch and its
  source."
  [data self-ids]
  (let [source (:tokens-source data)]
    {:tokens-source (when-not (contains? self-ids source) source)}))

(defn- self-ids
  "The data `:id`s of the compared documents."
  [& datas]
  (into #{} (keep :id) datas))

;; --- Shape tree ---
;;
;; `three-way-entities` classifies shapes one by one, while containment
;; and child order are relations between them. The helpers below put the
;; tree back: they find same-parent reorders for the classification and
;; apply the tree-shape policies (`*policies*`) to a page's result. They
;; work in the roles of `three-way-entities`: `to` is the target of the
;; change (theirs) and `oo` its source (ours).

(defn- index-of
  [coll x]
  (first (keep-indexed (fn [i v] (when (= v x) i)) coll)))

(defn- subtree-ids
  "`id` plus all its descendants' ids, walking `:shapes` in `objects`."
  [objects id]
  (loop [pending [id] out []]
    (if (empty? pending)
      out
      (let [cur (peek pending)]
        (recur (into (pop pending) (get-in objects [cur :shapes]))
               (conj out cur))))))

(defn- shape-depth
  "Depth of a shape in its objects tree (root = 0). Used to order moves so a
  container is relocated before the shapes the branch moved into it."
  [objects id]
  (loop [id id d 0]
    (let [p (:parent-id (get objects id))]
      (if (and p (not= p id) (contains? objects p))
        (recur p (inc d))
        d))))

(defn- root-id?
  "True for the page root and for a missing parent."
  [id]
  (or (nil? id) (= id uuid/zero)))

(defn- preorder-ids
  "`id` and its descendants in `objects`, parents first and children in
  `:shapes` order."
  [objects id]
  (loop [stack (list id) out []]
    (if (empty? stack)
      out
      (let [cur (first stack)]
        (recur (into (rest stack) (reverse (get-in objects [cur :shapes])))
               (conj out cur))))))

(defn- relative-order
  [shapes keep]
  (filterv #(contains? keep %) shapes))

(defn- child-reorder
  "Relative order, on each side, of the children `os` shares with `bs`
  (and with `ts` when `theirs?`), when `os` changes it; nil otherwise.
  Equal vectors short-circuit, so an untouched parent costs one `=`."
  [bs ts os theirs?]
  (when-not (or (identical? bs os) (= bs os))
    (let [keep (cond-> (set/intersection (set bs) (set os))
                 theirs? (set/intersection (set ts)))]
      (when (> (count keep) 1)
        (let [order-b (relative-order bs keep)
              order-o (relative-order os keep)]
          (when (not= order-b order-o)
            {:base   order-b
             :theirs (when theirs? (relative-order ts keep))
             :ours   order-o}))))))

(defn- shape-reorders
  "Parent id -> `child-reorder` for every parent whose children `oo`
  reorders against `bo`."
  [bo to oo]
  (persistent!
   (reduce-kv (fn [acc id o]
                (let [os (:shapes o)
                      b  (when (some? os) (get bo id))]
                  (if (nil? b)
                    acc
                    (let [t (get to id)]
                      (if-let [r (child-reorder (:shapes b) (:shapes t) os (some? t))]
                        (assoc! acc id r)
                        acc)))))
              (transient {})
              (or oo {}))))

(defn- classification-objects
  "The stripped objects maps (see `strip-shapes`) a page's shapes are
  classified on, plus the same-parent reorders `oo` makes.

  Under `:same-parent-reorder :merge` a reordered parent carries the
  relative order of its shared children as `:shapes` on every side that
  has it, so the reorder classifies as a change of the parent and both
  sides reordering it differently as a conflict on it. `:refuse` finds
  the reorders without classifying them; `:ignore` skips the scan."
  [bo to oo]
  (let [mode     (policy :same-parent-reorder)
        reorders (if (= :ignore mode) {} (shape-reorders bo to oo))
        inject   (fn [objects side]
                   (if (and (= :merge mode) (seq reorders))
                     (reduce-kv (fn [acc id r]
                                  (if (contains? acc id)
                                    (assoc-in acc [id :shapes] (get r side))
                                    acc))
                                objects
                                reorders)
                     objects))]
    {:sbo      (inject (strip-shapes bo) :base)
     :sto      (inject (strip-shapes to) :theirs)
     :soo      (inject (strip-shapes oo) :ours)
     :reorders reorders}))

(defn- tree-modes
  "The tree-shape policies in the roles of `three-way-entities` for `dir`.

  The policies name the documents and the engine handles two role
  shapes: `:lost`, the target deleted a container the source edits
  inside (the source file deleted P and the branch added into it, when
  merging), and `:dropped`, the source deleted a container the target
  edits into (the branch deleted F while the source file edited inside
  it, when merging). A merge maps each policy to its own shape; an
  update from the source file swaps the
  roles, so each policy drives the other shape through the alternative
  that means the same thing for the documents.

  A mechanism's alternatives:
    `:lost`    `:conflict` (a `:modify-delete` conflict on the container:
               `:branch` restores it as the source has it, additions
               included, `:source` drops the source's shapes), `:refuse`,
               `:reparent-to-ancestor`, `:page-root`, `:cascade` (the
               container goes with its whole subtree).
    `:dropped` `:conflict` (a `:delete-modify` conflict on the container:
               `:branch` deletes the whole subtree knowingly, `:source`
               keeps it as the target has it), `:expand` (the target's
               shapes relocate to the container's slot in its parent),
               `:page-root`, `:refuse`, `:cascade`."
  [dir]
  (let [update? (= dir :source->branch)
        add     (policy :addition-under-deleted-parent)
        cont    (policy :container-delete-over-target-edits)]
    {:order   (policy :same-parent-reorder)
     :lost    (if update?
                (get {:conflict :conflict :expand :reparent-to-ancestor :cascade :cascade}
                     cont :conflict)
                (get {:conflict :conflict :refuse :refuse
                      :reparent-to-ancestor :reparent-to-ancestor :page-root :page-root}
                     add :conflict))
     :dropped (if update?
                (get {:conflict :conflict :refuse :refuse
                      :reparent-to-ancestor :expand :page-root :page-root}
                     add :conflict)
                (get {:conflict :conflict :expand :expand :cascade :cascade}
                     cont :conflict))}))

(defn- lost-root
  "Highest shape on `id`'s ancestry in the source tree `oo`, `id`
  included, that the target deleted. The walk climbs while a shape is
  absent from the target `to`, either deleted there (it is in the base
  `bo`) or added by the source; nil when it meets no deleted shape."
  [bo to oo id]
  (loop [cur id top nil n (count oo)]
    (if (or (root-id? cur) (contains? to cur) (not (contains? oo cur)) (neg? n))
      top
      (recur (:parent-id (get oo cur))
             (if (contains? bo cur) cur top)
             (dec n)))))

(defn- target-subtree-edits
  "Ids in the target's subtree of `id`, `id` excluded, that the target
  added, changed or (unless `order-mode` is `:ignore`) reordered the
  children of, against the base."
  [bo to sbo sto order-mode id]
  (filterv (fn [d]
             (let [b (get bo d)]
               (or (nil? b)
                   (not= (strip-nil-attrs (get sbo d)) (strip-nil-attrs (get sto d)))
                   (and (not= :ignore order-mode)
                        (some? (child-reorder (:shapes b) nil (:shapes (get to d)) false))))))
           (rest (preorder-ids to id))))

(defn- source-deleted-roots
  "The ids of `deleted` whose parent in `to` is not in `deleted`: the
  topmost shapes of each deleted subtree."
  [to deleted]
  (filterv #(not (contains? deleted (:parent-id (get to %)))) deleted))

;; --- Moves against the target's tree ---
;;
;; A shape both sides keep and the source reparented lands where the
;; source put it only when the result holds that parent. The helpers
;; below find the moves the target's tree cannot take as they are, and
;; say what the classifier and the translation do with them.

(declare placement)

(defn- moves-into-deleted
  "`[id root]` for each of `ids` that both trees keep and the source
  reparented, in its tree `oo`, under a container the target deleted.
  `root` is the highest deleted shape on the new parent's ancestry (see
  `lost-root`), so the move joins that container's region like an
  addition under it."
  [bo to oo ids]
  (into []
        (keep (fn [id]
                (let [p (:parent-id (get oo id))]
                  (when (and (contains? bo id)
                             (contains? to id)
                             (contains? oo id)
                             (not= p (:parent-id (get bo id))))
                    (when-let [r (lost-root bo to oo p)]
                      [id r])))))
        ids))

(defn- without-lost-moves
  "The clean `changes` without the containment the region conflicts
  decide for the moves `moved` (`moves-into-deleted`): the `:parent-id`
  and `:frame-id` of each moved shape, and the `:frame-id` that the
  shapes travelling inside it change only by travelling. An entry left
  with no attr leaves the summary; one with other edits stays clean,
  since those apply whatever the resolution."
  [changes oo moved]
  (let [roots      (into #{} (map first) moved)
        travelling (into #{} (mapcat #(subtree-ids oo %)) roots)]
    (into []
          (keep (fn [{:keys [id status changed-attrs] :as c}]
                  (if (and (= :modified status) (contains? travelling id) (map? changed-attrs))
                    (let [ca (cond
                               (contains? roots id)                 (dissoc changed-attrs :parent-id :frame-id)
                               (contains? changed-attrs :parent-id) changed-attrs
                               :else                                (dissoc changed-attrs :frame-id))]
                      (when (seq ca) (assoc c :changed-attrs ca)))
                    c)))
          changes)))

(defn- landed-move
  "The `:mov-objects` change `ch` (`page-move-changes`) as the result can
  take it, or nil when it cannot land. Its parent may be missing from
  the target `to` and from the shapes the merge creates (`all-adds`):
  an addition the exclusion dropped, or a container the target deleted
  (`lost`, id -> lost root). Under `:reparent-to-ancestor` and
  `:page-root` the latter lands where an addition there would
  (`placement`). Otherwise the shape stays where the target has it: the
  region conflict was resolved to the target, or the policy drops or
  refuses the region's edits."
  [ch oo to all-adds lost lost-mode root-id]
  (let [{:keys [parent-id shapes]} ch
        id (first shapes)]
    (cond
      (or (not (contains? oo parent-id))
          (contains? to parent-id)
          (contains? all-adds parent-id))
      ch

      (and (contains? lost id)
           (contains? #{:reparent-to-ancestor :page-root} lost-mode))
      (let [{:keys [parent index]} (placement oo to all-adds lost-mode root-id id)]
        (assoc ch :parent-id parent :index index)))))

(defn- crossed-moves
  "`{id others}` for each of `ids` that the three trees keep and the
  source reparented, in its tree `oo`, under a shape the target `to`
  holds inside `id`'s own subtree. The change pipeline refuses a move
  that would put a shape inside itself, so taking both sides' moves
  would drop this one. `others` are the shapes on the target's path from
  the new parent up to `id` that the target reparented: the moves that
  cross this one."
  [bo to oo ids]
  (into {}
        (keep (fn [id]
                (let [p (:parent-id (get oo id))]
                  (when (and (contains? bo id)
                             (contains? to id)
                             (contains? oo id)
                             (not= p (:parent-id (get bo id))))
                    (let [path   (loop [cur p out [] n (count to)]
                                   (cond
                                     (= cur id)          out
                                     (or (root-id? cur)
                                         (not (contains? to cur))
                                         (neg? n))       nil
                                     :else               (recur (:parent-id (get to cur)) (conj out cur) (dec n))))
                          others (filterv (fn [s]
                                            (and (contains? bo s)
                                                 (not= (:parent-id (get to s)) (:parent-id (get bo s)))))
                                          path)]
                      (when (seq others) [id others]))))))
        ids))

(defn- crossing-restores
  "The shapes whose moves cross a move of the source (`crossed`, see
  `crossed-moves`) that `resolutions` takes: they go back where the
  source has them."
  [crossed resolutions]
  (into #{}
        (comp (filter #(= :branch (attr-side (get resolutions %) :parent-id)))
              (mapcat crossed))
        (keys crossed)))

(defn- crossed-move-pass
  "Report each move of the source that crosses moves of the target
  (`crossed-moves`) as a conflict on the moved shape, naming the shapes
  whose moves cross it in `:subtree-edits` (`[{:id :label}]`). Resolved
  to `:branch`, the moved shape and those shapes land where the source
  has them; resolved to `:source`, both stay where the target has them.
  The conflict replaces the shape's clean change, so one key names one
  entity, and it takes the source's other edits of the shape with it.
  It carries no `:changed-attrs`: every one of those attrs changed on
  the source alone, so a per-attr resolution would prefill them all and
  settle the containment without anybody choosing it. A shape already
  in conflict keeps its conflict, which now names those shapes, and its
  `:parent-id` choice decides. The shapes travelling inside the moved
  one keep only the attrs the conflict does not decide
  (`without-lost-moves`)."
  [{:keys [changes conflicts] :as res} bo to oo page-id]
  (let [crossed (crossed-moves bo to oo
                               (into [] (comp (filter #(or (= :modified (:status %))
                                                           (= :modify-modify (:reason %))))
                                              (map :id))
                                     (concat changes conflicts)))]
    (if (empty? crossed)
      res
      (let [label  (fn [id] (entity-label :shape (or (get oo id) (get to id))))
            edits  (fn [id] (mapv (fn [s] {:id s :label (label s)}) (get crossed id)))
            held   (into #{} (comp (map :id) (filter crossed)) conflicts)
            fresh  (into [] (remove held) (keys crossed))
            fresh? (set fresh)]
        {:changes   (-> (into [] (remove (comp fresh? :id)) changes)
                        (without-lost-moves oo (mapv (fn [id] [id id]) fresh)))
         :conflicts (into (mapv (fn [{:keys [id] :as c}]
                                  (if (contains? crossed id)
                                    (assoc c :subtree-edits (edits id))
                                    c))
                                conflicts)
                          (map (fn [id]
                                 {:kind :shape :status :conflict :id id :page-id page-id
                                  :reason :modify-modify :label (label id)
                                  :subtree-edits (edits id)}))
                          fresh)}))))

(defn- tree-policy-pass
  "Apply the tree-shape policies (`tree-modes`) to one page's shape
  result `res` from `three-way-entities`.

  `:same-parent-reorder :refuse` adds an `:unsupported` `:shape-order`
  entry per reordered parent the merge would have to reorder.

  `:lost` gathers the source's additions, its changes to shapes the
  target deleted, and its moves of shapes the target keeps into a
  container the target deleted (`moves-into-deleted`), under the
  highest deleted shape on their path (`lost-root`). `:conflict`
  replaces them with one `:modify-delete` conflict on that shape:
  resolved to `:branch` it restores the shape and its subtree as the
  source has them, additions and moved shapes included; resolved to
  `:source` it leaves them out, so a moved shape stays where the target
  has it. A moved shape's clean change keeps only the attrs the conflict
  does not decide (`without-lost-moves`). `:refuse` adds an
  `:unsupported` `:shape-orphan` entry per deleted shape holding an
  addition or a move. The other alternatives act in
  `page-shape-changes`.

  `:dropped` looks at the topmost shapes the source deleted whose
  subtree the target edited (added, changed or reordered something in).
  `:conflict` turns each into one `:delete-modify` conflict that replaces
  its `:deleted` entry and every entry inside its subtree: resolved to
  `:branch` the whole subtree goes, resolved to `:source` it stays as the
  target has it. `:refuse` adds an `:unsupported` `:shape-orphan` entry
  per such shape the target added inside. The other alternatives act in
  `page-shape-changes`.

  A region conflict lists the shapes it decides for in `:subtree-edits`
  (`[{:id :label}]`). Without any of these cases the pass returns `res`
  as it is."
  [{:keys [changes conflicts] :as res} bo to oo sbo sto reorders page-id modes]
  (let [{lost-mode :lost dropped-mode :dropped order-mode :order} modes
        label   (fn [id] (entity-label :shape (or (get oo id) (get to id) (get bo id))))
        edits   (fn [ids] (mapv (fn [id] {:id id :label (label id)}) ids))
        entry   (fn [m] (assoc m :kind (:kind m :shape) :page-id page-id :label (label (:id m))))
        added?  #(= :added (:status %))

        refused-orders
        (when (= :refuse order-mode)
          (into [] (keep (fn [[id {:keys [theirs ours]}]]
                           (when (not= theirs ours)
                             (entry {:kind :shape-order :status :unsupported :id id
                                     :policy :same-parent-reorder}))))
                reorders))

        ;; [id root] for the existing shapes the source moved into a
        ;; container the target deleted
        moved
        (when (contains? #{:conflict :refuse} lost-mode)
          (moves-into-deleted bo to oo
                              (into [] (comp (filter #(or (= :modified (:status %))
                                                          (= :modify-modify (:reason %))))
                                             (map :id))
                                    (concat changes conflicts))))

        ;; [id root] for the source's edits inside a container the target
        ;; deleted, in result order, its moves there last
        lost
        (-> (case lost-mode
              :conflict (into [] (keep (fn [{:keys [id]}]
                                         (when-let [r (lost-root bo to oo id)] [id r])))
                              (concat (filter added? changes)
                                      (filter #(= :modify-delete (:reason %)) conflicts)))
              :refuse   (into [] (keep (fn [{:keys [id]}]
                                         (when-let [r (lost-root bo to oo id)] [id r])))
                              (filter added? changes))
              [])
            (into moved))
        lost-ids (into #{} (map first) lost)
        lost-by  (group-by second lost)

        ;; topmost shapes the source deleted whose subtree the target edited
        dropped
        (if (contains? #{:conflict :refuse} dropped-mode)
          (let [deleted (into #{} (comp (filter #(or (= :deleted (:status %))
                                                     (= :delete-modify (:reason %))))
                                        (map :id))
                              (concat changes conflicts))]
            (into [] (keep (fn [f]
                             (let [e (cond->> (target-subtree-edits bo to sbo sto order-mode f)
                                       (= :refuse dropped-mode) (filterv #(not (contains? bo %))))]
                               (when (seq e) [f e]))))
                  (source-deleted-roots to deleted)))
          [])
        dropped-in (into #{} (mapcat (fn [[f _]] (preorder-ids to f))) dropped)]

    (if (and (empty? refused-orders) (empty? lost) (empty? dropped))
      res
      (let [lost-conflict?    (= :conflict lost-mode)
            dropped-conflict? (= :conflict dropped-mode)
            region-edits      (merge (into {} (map (fn [[r pairs]]
                                                     [r (edits (into [] (comp (map first) (remove #{r})) pairs))]))
                                           (when lost-conflict? lost-by))
                                     (when dropped-conflict? (into {} (map (fn [[f e]] [f (edits e)])) dropped)))
            own-reason        (fn [id] (if (contains? lost-by id) :modify-delete :delete-modify))
            absorbed?         (fn [{:keys [id status reason]}]
                                (or (and lost-conflict? (contains? lost-ids id)
                                         (or (= :added status) (= :modify-delete reason))
                                         (not (contains? region-edits id)))
                                    (and dropped-conflict? (contains? dropped-in id)
                                         (or (= :deleted status) (= :delete-modify reason)))))
            kept-conflicts    (into [] (remove absorbed?) conflicts)
            own               (into #{} (keep (fn [{:keys [id reason]}]
                                                (when (and (contains? region-edits id)
                                                           (= reason (own-reason id)))
                                                  id)))
                                    kept-conflicts)
            conflicts'        (-> (mapv (fn [c]
                                          (if (and (contains? own (:id c))
                                                   (= (:reason c) (own-reason (:id c))))
                                            (assoc c :subtree-edits (get region-edits (:id c)))
                                            c))
                                        kept-conflicts)
                                  (into (comp (remove own)
                                              (map (fn [r]
                                                     (entry {:status :conflict :id r
                                                             :reason (own-reason r)
                                                             :subtree-edits (get region-edits r)}))))
                                        (keys region-edits)))
            refused-orphans   (concat
                               (when (= :refuse lost-mode)
                                 (map (fn [[r pairs]]
                                        (entry {:kind :shape-orphan :status :unsupported :id r
                                                :policy :addition-under-deleted-parent
                                                :shapes (mapv first pairs)}))
                                      lost-by))
                               (when (= :refuse dropped-mode)
                                 (map (fn [[f e]]
                                        (entry {:kind :shape-orphan :status :unsupported :id f
                                                :policy :addition-under-deleted-parent
                                                :shapes e}))
                                      dropped)))]
        {:changes   (-> (into [] (remove absorbed?) changes)
                        (cond-> lost-conflict? (without-lost-moves oo moved))
                        (into refused-orders)
                        (into refused-orphans))
         :conflicts conflicts'}))))

(defn- page-scoped
  "`diff`, a `three-way-entities` result over one page's collection, with
  every entry's id scoped to `page-id` as `[page-id id]`. A duplicated
  page keeps the ids of the page it copies, and a grid type or a plugin
  key repeats on every page, so a bare id names one entity per page and a
  resolution keyed by it would answer for all of them (see
  `page-resolutions`)."
  [page-id diff]
  (let [scope (partial mapv (fn [e] (update e :id (fn [id] [page-id id]))))]
    (-> diff
        (update :changes scope)
        (update :conflicts scope))))

(defn- diff-pages
  ([base theirs ours] (diff-pages base theirs ours nil :branch->source))
  ([base theirs ours only-pages dir]
   ;; `only-pages` bounds every page pass, the presence one included,
   ;; because `page-content` strips the shapes of every page it looks at
   ;; and that is most of what a whole-file comparison costs. It is the
   ;; caller's job to establish that `ours` cannot differ from `base`
   ;; outside that set (see `compute-merge`).
   (let [keep?    (if (some? only-pages) #(contains? only-pages %) (constantly true))
         bpi (or (:pages-index base) {}) tpi (or (:pages-index theirs) {}) opi (or (:pages-index ours) {})
         bids (into #{} (filter keep?) (keys bpi))
         tids (into #{} (filter keep?) (keys tpi))
         oids (into #{} (filter keep?) (keys opi))
         common (set/intersection bids tids oids)

         ;; page add/delete (mergeable: :page). Presence is diffed over the
         ;; page CONTENT so that deleting a page the other side edited raises
         ;; a delete conflict instead of silently dropping those edits;
         ;; content-only modifications are filtered out (granular passes own
         ;; them) and conflict payloads are slimmed (a full page is huge).
         presence (-> (three-way-entities (page-content-map bpi bids)
                                          (page-content-map tpi tids)
                                          (page-content-map opi oids)
                                          {:kind :page})
                      (presence-only)
                      (update :conflicts #(slim-conflict-sides slim-page %)))
         ;; page name/background/grid on common pages (mergeable: :page via mod-page)
         meta-map (fn [pi] (into {} (map (fn [id] [id (page-meta (get pi id))])) common))
         meta-diff (three-way-entities (meta-map bpi) (meta-map tpi) (meta-map opi) {:kind :page})
         ;; residual page attrs on common pages (NOT mergeable -> refused, never dropped)
         extra-map (fn [pi] (into {} (map (fn [id] [id (page-extra (get pi id))])) common))
         extra-diff (three-way-entities (extra-map bpi) (extra-map tpi) (extra-map opi) {:kind :page-attrs})
         ;; page order on common pages. The entity id is `:page-order` (NOT a
         ;; bare `:order`) so its conflict resolution cannot collide with the
         ;; token-set-order one and matches what `compute-changes` reads.
         order-of (fn [data] (filterv common (or (:pages data) [])))
         order (three-way-entities {:page-order (order-of base)} {:page-order (order-of theirs)} {:page-order (order-of ours)}
                                   {:kind :page-order})
         ;; guides / flows per common page (mergeable: :page-guide / :page-flow)
         sub-of (fn [data pid k] (get-in data [:pages-index pid k] {}))
         guides-diffs (map (fn [pid]
                             (page-scoped pid
                                          (three-way-entities (sub-of base pid :guides)
                                                              (sub-of theirs pid :guides)
                                                              (sub-of ours pid :guides)
                                                              {:kind :page-guide :page-id pid})))
                           common)
         ;; an added or deleted flow carries itself whole as `:flow`, as
         ;; for shapes: the compare panel names the board it starts on,
         ;; which the open file may lack
         flows-diffs (map (fn [pid]
                            (let [bf (sub-of base pid :flows)
                                  of (sub-of ours pid :flows)]
                              (->> (update (three-way-entities bf
                                                               (sub-of theirs pid :flows)
                                                               of
                                                               {:kind :page-flow :page-id pid})
                                           :changes
                                           (partial mapv (fn [e]
                                                           (case (:status e)
                                                             :added   (assoc e :flow (get of (:id e)))
                                                             :deleted (assoc e :flow (get bf (:id e)))
                                                             e))))
                                   (page-scoped pid))))
                          common)
         ;; default-grids per common page (mergeable: :page-grid -> :set-default-grid)
         grids-diffs (map (fn [pid]
                            (page-scoped pid
                                         (three-way-entities (sub-of base pid :default-grids)
                                                             (sub-of theirs pid :default-grids)
                                                             (sub-of ours pid :default-grids)
                                                             {:kind :page-grid :page-id pid})))
                          common)
         ;; page-level plugin-data per common page (mergeable: :page-plugin -> :set-plugin-data)
         plugin-of (fn [data pid] (flatten-plugin-data (get-in data [:pages-index pid :plugin-data] {})))
         plugins-diffs (map (fn [pid]
                              (page-scoped pid
                                           (three-way-entities (plugin-of base pid)
                                                               (plugin-of theirs pid)
                                                               (plugin-of ours pid)
                                                               {:kind :page-plugin :page-id pid})))
                            common)
         ;; objects (shapes) on common pages (mergeable: :shape). The shapes
         ;; are diffed STRIPPED of derived attrs (`shape-ignored-attrs`) and
         ;; with the same-parent reorders folded in as `:shapes` of their
         ;; parent (`classification-objects`), so derived churn neither shows
         ;; up as a change nor manufactures false conflicts, while a reorder
         ;; is a change of the parent. The page root frame (uuid/zero) is
         ;; skipped unless the reordering touches it: top-level layer order
         ;; is a real, user-meaningful change.
         modes     (tree-modes dir)
         obj-diffs (map (fn [pid]
                          (let [bo  (get-in base [:pages-index pid :objects] {})
                                to  (get-in theirs [:pages-index pid :objects] {})
                                oo  (get-in ours [:pages-index pid :objects] {})
                                {:keys [sbo sto soo reorders]} (classification-objects bo to oo)
                                res (three-way-entities sbo sto soo
                                                        {:kind :shape :page-id pid
                                                         :ignore-ids (if (contains? reorders uuid/zero)
                                                                       #{}
                                                                       #{uuid/zero})})
                                ;; enrich each entry with the shape's type/component
                                ;; nature, read from whichever side still has it
                                enrich (fn [e]
                                         (merge e (shape-display-meta
                                                   (or (get oo (:id e))
                                                       (get to (:id e))
                                                       (get bo (:id e))))))
                                ;; conflict payloads must carry the FULL shapes
                                ;; (the diff classified stripped copies, but the
                                ;; conflict UI renders real previews that need
                                ;; :selrect/:points/:transform)
                                rehydrate (fn [e]
                                            (assoc e
                                                   :base (get bo (:id e))
                                                   :source (get to (:id e))
                                                   :branch (get oo (:id e))))
                                ;; an added or deleted shape is missing from
                                ;; one of the two documents, and the compare
                                ;; panel may have that one open: the entry
                                ;; carries the FULL shape as the side that
                                ;; holds it has it, so the panel can draw it
                                ;; and say what it is. `:shape` names no side,
                                ;; so `doc-sides` leaves it alone
                                with-shape (fn [e]
                                             (case (:status e)
                                               :added   (assoc e :shape (get oo (:id e)))
                                               :deleted (assoc e :shape (or (get bo (:id e))
                                                                            (get to (:id e))))
                                               e))
                                passed (-> (tree-policy-pass res bo to oo sbo sto reorders pid modes)
                                           ;; a copy's attrs no more than one
                                           ;; side overrode are not conflicts
                                           ;; (see `copy-conflict-sides`)
                                           (settle-copy-conflicts sbo sto soo to oo)
                                           (crossed-move-pass bo to oo pid))]
                            {:changes   (mapv (fn [e]
                                                ;; a `:refuse` entry names the
                                                ;; container it could not place
                                                ;; under; it is not a shape to
                                                ;; display
                                                (if (= :unsupported (:status e))
                                                  e
                                                  (-> e enrich with-shape)))
                                              (:changes passed))
                             :conflicts (mapv (comp rehydrate enrich) (:conflicts passed))}))
                        common)]
     (merge-results (concat [presence meta-diff extra-diff order]
                            guides-diffs flows-diffs grids-diffs plugins-diffs obj-diffs)))))

;; --- Tokens ---
;;
;; Every token change is mergeable. Token *values* (tokens within an
;; existing set) carry kind :token -> :set-token. Structural changes
;; carry their own kinds, each translated by `compute-changes`: set
;; add/delete :token-set, rename/description :token-set-rename, set order
;; :token-set-order, themes :token-theme, and activation, which the
;; document keeps in `:tokens-status` rather than in the lib: active themes
;; :token-active-themes and active sets :token-active-sets, both written
;; back as one :set-tokens-status.

(defn- lib-set-ids
  [lib]
  (if lib (into #{} (map ctob/get-id) (ctob/get-sets lib)) #{}))

(defn- lib-set-order
  [lib]
  (if lib (mapv ctob/get-id (ctob/get-sets lib)) []))

(defn- lib-set-meta
  "set-id -> [name description] for each set."
  [lib]
  (if lib
    (into {} (map (fn [s] [(ctob/get-id s) [(ctob/get-name s) (ctob/get-description s)]]))
          (ctob/get-sets lib))
    {}))

(declare lib-tokens-by-id)

(defn- set-content
  "Normalized token-set value (metadata + tokens) for the presence pass, so
  deleting a set the other side edited raises a delete conflict."
  [lib set-id]
  (when (and lib (ctob/get-set lib set-id))
    (let [s (ctob/get-set lib set-id)]
      {:id set-id
       :name (ctob/get-name s)
       :description (ctob/get-description s)
       :tokens (lib-tokens-by-id lib set-id)})))

(defn- set-content-map
  [lib]
  (into {} (map (fn [sid] [sid (set-content lib sid)]))
        (if lib (map ctob/get-id (ctob/get-sets lib)) [])))

(defn- slim-set
  "Compact token-set summary for conflict payloads."
  [s]
  (when s
    {:id (:id s) :name (:name s) :tokens (count (:tokens s))}))

(defn- set-restore-attrs
  "Attrs to (re)create a set in the target. A brand-new set (absent from
  the base) carries metadata only — its tokens are added by the per-token
  pass. A RESTORED set (present in the base, deleted on the other side)
  must carry its tokens too: the per-token pass skips sets deleted on
  either side."
  [lib base-lib set-id]
  (let [s     (ctob/get-set lib set-id)
        attrs {:id set-id :name (ctob/get-name s) :description (ctob/get-description s)}]
    (if (and base-lib (ctob/get-set base-lib set-id))
      (assoc attrs :tokens (ctob/get-tokens lib set-id))
      attrs)))

(defn- set-rename-attrs
  "Attrs to rename a set: take branch's name/description but keep the SOURCE's
  tokens — emitted before the per-token pass, which then layers branch's
  token edits on top. `:set-token-set`/`update-set` relocates the set and
  updates theme references for the new name."
  [source-lib branch-lib set-id]
  (let [bs (ctob/get-set branch-lib set-id)]
    {:id set-id
     :name (ctob/get-name bs)
     :description (ctob/get-description bs)
     :tokens (ctob/get-tokens source-lib set-id)}))

(defn- set-meta-of
  [lib set-id]
  (let [s (ctob/get-set lib set-id)]
    [(ctob/get-name s) (ctob/get-description s)]))

(defn- set-rename-wins?
  "True when the rename/description change for `sid` is emitted: branch
  changed the set metadata and either the source left it at the base or the
  resolution takes branch. Those renames run before the set-order moves
  in the change list, so they settle the names the moves address."
  [bl ml ol resolutions sid]
  (let [b (set-meta-of bl sid)
        m (set-meta-of ml sid)
        o (set-meta-of ol sid)]
    (and (not= o b)
         (or (= m b)
             (= (get resolutions sid) :branch)))))

(defn- lib-tokens-by-id
  "token-id -> token (plain map) for a single set."
  [lib set-id]
  (if (and lib (ctob/get-set lib set-id))
    (into {} (map (fn [t] [(:id t) (into {} t)])) (vals (ctob/get-tokens lib set-id)))
    {}))

(defn- lib-themes
  "theme-id -> theme (plain map), excluding the internal hidden theme."
  [lib]
  (if lib
    (into {} (comp (remove #(= (:id %) ctob/hidden-theme-id))
                   (map (fn [t] [(:id t) (into {} t)])))
          (ctob/get-themes lib))
    {}))

(defn- active-theme-ids
  "The active theme ids of `data`'s `:tokens-status`."
  [data]
  (if-let [status (:tokens-status data)]
    (ctos/get-active-theme-ids status)
    #{}))

(defn- active-set-ids
  "The active set ids of `data`'s `:tokens-status`."
  [data]
  (if-let [status (:tokens-status data)]
    (ctos/get-active-set-ids status)
    #{}))

(defn- set-order-by-id
  "Set ids in their stored order, filtered to `ids`."
  [lib ids]
  (filterv ids (lib-set-order lib)))

(defn- set-name->path
  "Split a token-set name into its path vector (sets are referenced by
  path, separator \"/\")."
  [name]
  (str/split name #"/"))

(defn- diff-tokens
  [base theirs ours]
  (let [bl (:tokens-lib base) tl (:tokens-lib theirs) ol (:tokens-lib ours)
        bids (lib-set-ids bl) tids (lib-set-ids tl) oids (lib-set-ids ol)
        common (set/intersection bids tids oids)

        ;; set add/delete (mergeable: :token-set). Diffed over the set
        ;; CONTENT so deleting a set the other side edited raises a delete
        ;; conflict (see `presence-only`); payloads slimmed for the wire.
        presence (-> (three-way-entities (set-content-map bl) (set-content-map tl) (set-content-map ol)
                                         {:kind :token-set})
                     (presence-only)
                     (update :conflicts #(slim-conflict-sides slim-set %)))
        ;; set rename/description on common sets (mergeable: :token-set-rename)
        rename   (three-way-entities (select-keys (lib-set-meta bl) common)
                                     (select-keys (lib-set-meta tl) common)
                                     (select-keys (lib-set-meta ol) common)
                                     {:kind :token-set-rename})
        ;; set order on common sets. Entity id `:token-set-order` (NOT a bare
        ;; `:order`) so its resolution cannot collide with the page-order one.
        order-of (fn [lib] (filterv common (lib-set-order lib)))
        order    (three-way-entities {:token-set-order (order-of bl)} {:token-set-order (order-of tl)} {:token-set-order (order-of ol)}
                                     {:kind :token-set-order})
        ;; themes, excluding hidden (mergeable: :token-theme)
        themes   (three-way-entities (lib-themes bl) (lib-themes tl) (lib-themes ol)
                                     {:kind :token-theme})
        ;; activation, read off each document's tokens status (mergeable:
        ;; :token-active-themes and :token-active-sets)
        active-themes (three-way-entities {:active-themes (active-theme-ids base)}
                                          {:active-themes (active-theme-ids theirs)}
                                          {:active-themes (active-theme-ids ours)}
                                          {:kind :token-active-themes})
        active-sets (three-way-entities {:active-sets (active-set-ids base)}
                                        {:active-sets (active-set-ids theirs)}
                                        {:active-sets (active-set-ids ours)}
                                        {:kind :token-active-sets})
        ;; per-token values (mergeable: :token). Sets deleted on either side
        ;; relative to the base are decided wholesale at set level (delete or
        ;; delete-conflict), so their per-token diff would only add redundant
        ;; token-level noise — skip them.
        set-ids  (set/union bids tids oids)
        deleted-on-a-side? (fn [sid]
                             (and (contains? bids sid)
                                  (or (not (contains? tids sid))
                                      (not (contains? oids sid)))))
        tokens   (map (fn [sid]
                        (three-way-entities (lib-tokens-by-id bl sid)
                                            (lib-tokens-by-id tl sid)
                                            (lib-tokens-by-id ol sid)
                                            {:kind :token :set-id sid}))
                      (remove deleted-on-a-side? set-ids))]
    (merge-results (concat [presence rename order themes active-themes active-sets] tokens))))

(defn remap-refs
  "Rewrite cross-file references in `data` through `id-map`
  ({old-id -> new-id}): the file and media refs every shape holds
  (`cfh/shape-ref-paths` and `cfh/legacy-shape-ref-paths`) and the page
  default grid colours (`cfh/relink-containers`), plus the `:media`
  collection keys and library-color `:image` ids, the surface
  `binfile.common/process-file` remaps when it copies a file. Each media
  object's owning `:file-id` is rewritten as well, as `remap-changes`
  does for `:add-media` and `:mod-media`. The document's own `:id` and
  its `:tokens-source` are rewritten too, so a
  document moved into another file's id space names that file as itself,
  and a tokens source that named the old file names the new one, which
  `set-tokens-source` and `get-effective-tokens-source` read as self.

  A branch stores no data of its own: its state is its source's base
  snapshot with the branch's op log replayed over it
  (`binfile.common/branch-file-data`). What it inherited from the base
  keeps the source's ids, but the references the branch writes itself
  name the branch file and the media rows it owns. Before diffing or
  merging against another file those references must be normalized to
  the target's ids; otherwise (a) every affected entity looks modified,
  inflating the diff/conflicts, and (b) merged references cannot be
  resolved in the target file — repair would detach components and
  images would break. Ids not present in `id-map` (external libraries)
  are left untouched."
  [data id-map]
  (if (empty? id-map)
    data
    (let [lookup #(get id-map % %)]
      (-> data
          (d/update-when :id #(if (uuid? %) (lookup %) %))
          (d/update-when :tokens-source lookup)
          (cfh/relink-containers lookup)
          (d/update-when :media
                         (fn [media]
                           (reduce-kv (fn [res k v]
                                        (let [id      (lookup k)
                                              file-id (:file-id v)
                                              owner   (some-> file-id lookup)]
                                          (if (and (= id k) (= owner file-id))
                                            res
                                            (-> res
                                                (dissoc k)
                                                (assoc id (cond-> (assoc v :id id)
                                                            (some? file-id) (assoc :file-id owner)))))))
                                      media
                                      media)))
          (d/update-when :colors
                         (fn [colors]
                           (reduce-kv (fn [res k v]
                                        (let [image-id (get-in v [:image :id])
                                              new-id   (some-> image-id lookup)]
                                          (if (or (nil? image-id) (= new-id image-id))
                                            res
                                            (assoc-in res [k :image :id] new-id))))
                                      colors
                                      colors)))))))

(defn- remap-op
  "Rewrite the references of one `:mod-obj` operation through `lookup`.
  A `:set` value is relinked as that attr of a shape: a reference arrives
  as the attr's own value (`:component-file`) or nested in it (`:fills`,
  `:metadata`, …). An `:assign` value is a partial shape already."
  [{:keys [attr val value] :as op} lookup]
  (case (:type op)
    :set
    (if (some? val)
      (let [shape  {attr val}
            shape' (cfh/relink-shape shape lookup)]
        (if (identical? shape shape') op (assoc op :val (get shape' attr))))
      op)

    :assign
    (let [value' (cfh/relink-shape value lookup)]
      (if (identical? value value') op (assoc op :value value')))

    op))

(defn remap-changes
  "Rewrite the cross-file references of a change vector through `id-map`,
  the counterpart of `remap-refs` for the changes `compute-changes` emits.
  A change computed in the source file's id space has to be applied in the
  target's, because a reference is only a reference in the file it names: a
  fill whose `:fill-color-ref-file` names another file loses its link, and so
  does an instance whose `:component-file` does.

  Each change type that can carry a reference is relinked where it does:

  - `:add-obj`: the `:obj` shape (`cfh/relink-shape`);
  - `:mod-obj`: the value of each `:set` and `:assign` operation
    (`remap-op`);
  - `:add-page`: the `:page`, its shapes and default grids
    (`cfh/relink-page`);
  - `:set-default-grid`: the grid colour of `:params`
    (`cfh/relink-grid-params`);
  - `:add-component`, `:mod-component`: the `:objects` a deleted
    component keeps (`cfh/relink-objects`);
  - `:add-color`, `:mod-color`: the library color's `:image` id;
  - `:add-media`, `:mod-media`: the media object's `:id` and `:file-id`
    (its `:media-id` is a storage key and must not be touched);
  - `:del-media`: the top-level `:id`;
  - `:set-tokens-source`: `:file-id` and `:library-id`.

  The top-level `:id` of the other delete changes (`:del-color`,
  `:del-typography`, `:del-component`, `:del-obj`, `:del-page`) is left
  alone: those name entities the two files share by id, never a media
  row, and only a media id or the file id is ever a key of `id-map`. The
  token changes are left alone too: no id in `id-map` is a token id."
  [changes id-map]
  (if (empty? id-map)
    changes
    (let [lookup #(get id-map % %)]
      (mapv (fn [change]
              (case (:type change)
                :add-obj
                (d/update-when change :obj cfh/relink-shape lookup)

                :mod-obj
                (d/update-when change :operations
                               (fn [ops] (mapv #(remap-op % lookup) ops)))

                :add-page
                (d/update-when change :page cfh/relink-page lookup)

                :set-default-grid
                (d/update-when change :params cfh/relink-grid-params lookup)

                (:add-component :mod-component)
                (d/update-when change :objects cfh/relink-objects lookup)

                (:add-color :mod-color)
                (d/update-in-when change [:color :image :id] lookup)

                (:add-media :mod-media)
                (-> change
                    (d/update-in-when [:object :id] lookup)
                    (d/update-in-when [:object :file-id] lookup))

                :del-media
                (d/update-when change :id lookup)

                :set-tokens-source
                (-> change
                    (d/update-when :file-id lookup)
                    (d/update-when :library-id lookup))

                change))
            changes))))

(defn- strip-modified-at
  "Remove the `:modified-at` bookkeeping timestamp from every entry of an
  indexed collection (components, colors, typographies).

  `:modified-at` is a \"last touched\" stamp refreshed on EVERY apply
  (`components-list/touch`, `types.library/touch`): diffing it flags
  spurious `:modified` entries — e.g. an update-from-source restamps the
  copied entities, making them differ from the source forever after — and, when
  both sides edited the same entity, spurious `:modify-modify` conflicts
  whose only difference is the timestamp. Dropping it is safe because the
  change pipeline regenerates it on apply anyway."
  [index]
  (persistent!
   (reduce-kv (fn [acc id v]
                (assoc! acc id (dissoc v :modified-at)))
              (transient {})
              (or index {}))))

(def ^:private flip-doc
  "The other document, for a side or a copy rule reason named after one;
  anything else (`:open`, `:follows-component`) names none."
  {:source          :branch
   :branch          :source
   :override-source :override-branch
   :override-branch :override-source})

(defn- flip-decision
  "A copy rule decision `{:side .. :reason ..}` named after the other
  document."
  [decision]
  (-> decision
      (update :side #(get flip-doc % %))
      (update :reason #(get flip-doc % %))))

(defn- doc-sides
  "Rewrite one summary entry from the comparison roles to the documents.

  `three-way-entities` reports entries in the `:branch->source` roles: the
  `theirs` value under `:source`, the `ours` value under `:branch`. For
  `:source->branch` the engine runs with those roles fed the other way
  round (so the reported changes are the source's), and this renames the
  payload back before `compute-merge` reports it: the two entity sides,
  the two values inside every `:changed-attrs` pair, the two delete
  reasons, and the sides and reasons of the copy rule's `:settled`
  decisions. `:delete-modify` names the branch's deletion against the
  source's modification and `:modify-delete` the branch's modification
  against the source's deletion: the same meaning in both directions."
  [{:keys [status changed-attrs settled] :as entry}]
  (let [entry (cond-> entry
                (map? changed-attrs)
                (assoc :changed-attrs
                       (into {} (map (fn [[k v]] [k {:source (:branch v) :branch (:source v)}]))
                             changed-attrs))

                (some? settled)
                (assoc :settled (-> settled
                                    (update :attrs update-vals flip-decision)
                                    (update :token-slots update-vals flip-decision))))]
    (if (= :conflict status)
      (-> entry
          (assoc :source (:branch entry) :branch (:source entry))
          (update :reason #(get {:delete-modify :modify-delete
                                 :modify-delete :delete-modify} % %)))
      entry)))

(defn change-key
  "Stable identity of one comparison entry, and the key an exclusion set
  (the compare panel's per-change selection, `compute-changes`'s
  `excluded`) names a change by. Format `kind/context/id`, the format the
  design-branches PoC used (`change-key` in
  `common/src/app/common/files/merge.cljc@2feb570d3f`): `context` is the
  entry's page (`:page-id`) or token set (`:set-id`) when it has one and
  empty otherwise, and a keyword id is spelled by name. A page-scoped id
  (`[page-id id]`, see `page-scoped`) is spelled by its `id` alone, since
  the context already names the page. `compute-merge` annotates every
  entry with this key and the merge filter computes the same key per
  entity, so a key the panel sends names exactly one entity of the
  comparison."
  [{:keys [kind page-id set-id id]}]
  (let [id (if (and (some? page-id) (vector? id) (= page-id (first id)))
             (second id)
             id)]
    (str (name kind) "/" (or page-id set-id "") "/" (if (keyword? id) (name id) id))))

(defn- shape-component-owner
  "The component a shape belongs to: `{:component-id .. :component-name
  ..}` for the nearest main instance up its parent chain, or nil when the
  shape belongs to none. The walk looks the shape up in `datas` in order
  (the source side first), so an entity one side deleted still resolves
  from the sides that carry it. The compare panel groups the per-change
  selection by this (its `group-changes`, mirroring the design-branches
  PoC's `component-owner-fn`)."
  [datas page-id id]
  (let [lookup (fn [id] (some (fn [data] (get-in data [:pages-index page-id :objects id])) datas))]
    (loop [id id n 1000]
      (when-let [shape (when (and (some? id) (not= id uuid/zero) (pos? n))
                         (lookup id))]
        (if (ctk/main-instance? shape)
          (let [cid (:component-id shape)]
            {:component-id   cid
             :component-name (some (fn [data] (get-in data [:components cid :name])) datas)})
          (recur (:parent-id shape) (dec n)))))))

(defn- decorate-entry
  "One summary entry with its `change-key` and, where the entity belongs
  to one, its owning component, so the compare panel can key and group
  what it shows without re-deriving either."
  [datas entry]
  (let [owner (case (:kind entry)
                :shape     (shape-component-owner datas (:page-id entry) (:id entry))
                :component (let [id (:id entry)]
                             {:component-id   id
                              :component-name (some (fn [data] (get-in data [:components id :name])) datas)})
                nil)]
    (cond-> (assoc entry :key (change-key entry))
      (some? owner) (merge owner))))

;; --- Copies of the components the source changes ---
;;
;; The summary says, for every local component whose main the source
;; changes, which copies the target holds after the integration and how
;; each will take the change: `sync-copies` runs after integrating, and
;; a copy follows the merged component except in the sync groups and
;; token slots it overrides (see "Component copies" above). Derived from
;; the three documents only: nothing here runs the sync. Named in the
;; comparison roles; `doc-copies` renames them.

(defn- main-shape-changes
  "What the source changed on one shape of a component's main, base `b`
  against source `o`: `{:groups #{group} :slots #{token-attr}}`, the
  sync groups whose attrs moved (`:shapes-group` for its children, as
  the sync names them) and the token slots whose token did, or nil when
  the change moves nothing a copy syncs."
  [b o]
  (when (and (some? b) (some? o) (not= b o))
    (let [b (strip-nil-attrs b)
          o (strip-nil-attrs o)
          {:keys [groups slots] :as res}
          (reduce-kv
           (fn [acc attr _]
             (case attr
               :shapes
               (update acc :groups conj :shapes-group)

               :applied-tokens
               (let [bt (:applied-tokens b) ot (:applied-tokens o)]
                 (update acc :slots into
                         (filter #(not= (get bt %) (get ot %)))
                         (set/union (set (keys bt)) (set (keys ot)))))

               (if-let [group (ctk/resolve-sync-group (:type o) attr)]
                 (update acc :groups conj group)
                 acc)))
           {:groups #{} :slots #{}}
           (shallow-attr-diff b o))]
      (when (or (seq groups) (seq slots))
        res))))

(defn- component-main-changes
  "`{main-shape-id changes}` (`main-shape-changes`) over the main of
  `component` the source `ours` changed against `base`, or nil when the
  source changed nothing a copy syncs. A main the base lacks is new, and
  no copy of it predates the change."
  [base ours {:keys [main-instance-id main-instance-page]}]
  (let [bo (get-in base [:pages-index main-instance-page :objects])
        oo (get-in ours [:pages-index main-instance-page :objects])]
    (when (and (contains? bo main-instance-id)
               (contains? oo main-instance-id)
               (not (identical? bo oo)))
      (not-empty
       (into {}
             (keep (fn [id]
                     (when-let [changes (main-shape-changes (get bo id) (get oo id))]
                       [id changes])))
             (subtree-ids oo main-instance-id))))))

(defn- copy-heads
  "`{component-id #{[page-id head-id]}}`: the copies of the components
  `mains` names (`{component-id main-instance-id}`) the target holds
  after the integration, those either side has minus the ones either
  side deleted, copies nested in a component's main included. A copy
  nested inside another copy counts when it refers to its component's
  main itself (a swapped one). Otherwise it refers to the outer copy's
  main, syncs through that component, and shows under it (see
  `component-copies`). Outside the pages `keep?` admits, `ours` equals
  `base` (see `compute-merge`), so the base stands in for it."
  [base theirs ours keep? mains]
  (let [objects (fn [data pid] (get-in data [:pages-index pid :objects]))
        pages   (into (set (keys (:pages-index theirs)))
                      (filter keep?)
                      (keys (:pages-index ours)))]
    (reduce
     (fn [acc pid]
       (let [bo    (objects base pid)
             to    (objects theirs pid)
             oo    (if (keep? pid) (objects ours pid) bo)
             head? (fn [objs {:keys [component-id shape-ref parent-id] :as shape}]
                     (and (contains? mains component-id)
                          (not (ctk/main-instance? shape))
                          (or (not (ctk/in-component-copy? (get objs parent-id)))
                              (= shape-ref (get mains component-id)))))
             kept? (fn [id]
                     (not (and (contains? bo id)
                               (or (not (contains? to id)) (not (contains? oo id))))))
             scan  (fn [acc objs]
                     (reduce (fn [acc shape]
                               (let [id (:id shape)]
                                 (if (and (head? objs shape) (kept? id))
                                   (update acc (:component-id shape) (fnil conj #{}) [pid id])
                                   acc)))
                             acc
                             (vals objs)))]
         (cond-> (scan acc to)
           (not (identical? oo to)) (scan oo))))
     {}
     pages)))

(defn- override-rank
  "Precedence of a copy's token slot decision when shapes of the copy
  decide it differently: an open slot over an override over following."
  [{:keys [side reason]}]
  (cond (= :open side)                 2
        (= :follows-component reason) 0
        :else                          1))

(defn- copy-summary
  "How the copy `head` of page `pid` takes the source's change to its
  component, whose main shapes `changes` maps (`component-main-changes`)
  and whose main shape ids are `main-ids`. Each shape of the copy pairs
  with the main shape its `:shape-ref` chain reaches (`lookup` resolves
  a ref on any page), and per changed sync group or token slot of that
  main shape it follows the component unless a side's copy shape has
  the group touched. When both sides have it touched, the side whose
  value the integration keeps holds the override: the source's when it
  changed the copy shape, the target's otherwise. A group can be both
  followed and kept when the copy's shapes differ; a token slot takes
  the strongest decision (`override-rank`). `::followed` holds the
  `[main-shape-id group-or-slot]` pairs the copy follows, which
  `with-copies-affected` reads, and `::by-shape` the same per copy
  shape, `{shape-id {:groups #{..} :slots #{..}}}`, which is what a
  copy nested in another component's main changes there (see
  `component-copies`). The summary leaves both out."
  [lookup main-ids changes pid head bo to oo]
  (let [main-of (fn [shape]
                  (loop [ref (:shape-ref shape) n 8]
                    (cond
                      (nil? ref)                 nil
                      (contains? main-ids ref)   ref
                      (pos? n)                   (recur (:shape-ref (lookup ref)) (dec n))
                      :else                      nil)))
        shape   (or (get oo head) (get to head))
        ids     (distinct (concat (when (contains? oo head) (subtree-ids oo head))
                                  (when (contains? to head) (subtree-ids to head))))
        res
        (reduce
         (fn [acc id]
           (let [ts (get to id)
                 os (get oo id)
                 s  (or os ts)
                 m  (main-of s)
                 {:keys [groups slots]} (get changes m)
                 tt (set (:touched ts))
                 ot (set (:touched os))
                 both (fn [] (if (and (some? os) (not= (strip-nil-attrs (get bo id))
                                                       (strip-nil-attrs os)))
                               :branch
                               :source))
                 acc (reduce
                      (fn [acc group]
                        (let [t? (contains? tt group) o? (contains? ot group)]
                          (if (or t? o?)
                            (update acc :keeps #(if (contains? % group)
                                                  %
                                                  (assoc % group (cond (and t? o?) (both) o? :branch :else :source))))
                            (-> acc
                                (update :follows conj group)
                                (update ::followed conj [m group])
                                (update-in [::by-shape id :groups] (fnil conj #{}) group)))))
                      acc
                      (sort groups))]
             (reduce
              (fn [acc slot]
                (let [group    (token-slot-group (:type s) slot)
                      t?       (and (some? group) (contains? tt group))
                      o?       (and (some? group) (contains? ot group))
                      decision (if (and t? o?)
                                 {:side :open :reason :override-both}
                                 {:side (if o? :branch :source) :reason (copy-reason t? o?)})]
                  (cond-> (update acc :token-slots
                                  #(let [prev (get % slot)]
                                     (if (and (some? prev) (>= (override-rank prev) (override-rank decision)))
                                       %
                                       (assoc % slot decision))))
                    (and (not t?) (not o?))
                    (-> (update ::followed conj [m slot])
                        (update-in [::by-shape id :slots] (fnil conj #{}) slot)))))
              acc
              (sort-by name slots))))
         {:follows #{} :keeps {} :token-slots {} ::followed #{} ::by-shape {}}
         ids)]
    (assoc res
           :id      head
           :page-id pid
           :label   (entity-label :shape shape))))

(defn- merge-main-changes
  "Two `{main-shape-id {:groups #{..} :slots #{..}}}` maps as one."
  [a b]
  (merge-with (fn [x y]
                {:groups (set/union (:groups x) (:groups y))
                 :slots  (set/union (:slots x) (:slots y))})
              a b))

(defn- component-copies
  "The `:copies` of the summary: one entry per local component the sync
  after the integration updates, with every copy the target holds after
  it and how the copy takes the change (`copy-summary`).

  A component the source changed directly (`component-main-changes`)
  comes first. As `sync-copies` does, the sync of a copy nested in
  another component's main changes that main in turn, in the groups and
  slots the nested copy follows (`::by-shape`), so that component
  cascades, round after round until nothing new changes. A component
  whose changes all come from nested copies carries `:via`, the id of
  the component whose copy first brought the change; one the source
  changed elsewhere in its main too carries none.

  The source's changes are bounded to the pages `only-pages` admits, as
  the page passes are; the copies are looked up on every page. Ordered
  by component name, then id."
  [base theirs ours only-pages]
  (let [keep?      (if (some? only-pages) #(contains? only-pages %) (constantly true))
        components (into {} (map (juxt :id identity)) (ctkl/components-seq ours))
        direct     (into {}
                         (keep (fn [{:keys [id main-instance-page] :as component}]
                                 (when (keep? main-instance-page)
                                   (when-let [changes (component-main-changes base ours component)]
                                     [id changes]))))
                         (vals components))]
    (when (seq direct)
      (let [heads     (copy-heads base theirs ours keep? (update-vals components :main-instance-id))
            lookup    (fn [id]
                        (some (fn [data]
                                (some #(get-in % [:objects id]) (vals (:pages-index data))))
                              [ours theirs base]))
            objs      (fn [data pid] (get-in data [:pages-index pid :objects]))
            target    (fn [pid] (if (keep? pid) (objs ours pid) (objs base pid)))
            summarize (fn [cid changes]
                        (let [{:keys [main-instance-id main-instance-page]} (get components cid)
                              main-ids (set (subtree-ids (objs ours main-instance-page) main-instance-id))]
                          (->> (get heads cid)
                               (map (fn [[pid head]]
                                      (copy-summary lookup main-ids changes pid head (objs base pid)
                                                    (objs theirs pid) (target pid))))
                               (sort-by (juxt :label (comp str :id)))
                               (vec))))
            ;; the component whose main holds the copy `id` of page `pid`
            owner     (fn [pid id]
                        (let [oo (target pid) to (objs theirs pid)
                              look #(or (get oo %) (get to %))]
                          (loop [id (:parent-id (look id)) n 1000]
                            (when-let [shape (when (and (some? id) (not= id uuid/zero) (pos? n))
                                               (look id))]
                              (if (ctk/main-instance? shape)
                                (:component-id shape)
                                (recur (:parent-id shape) (dec n)))))))
            limit     (inc (count components))
            [copies _ cascaded via]
            (loop [pending (set (keys direct))
                   copies  {}
                   changes direct
                   casc    {}
                   via     {}
                   round   0]
              (if (or (empty? pending) (> round limit))
                [copies changes casc via]
                (let [copies (reduce #(assoc %1 %2 (summarize %2 (get changes %2))) copies (sort pending))
                      [changes casc via next]
                      (reduce (fn [[changes casc via next :as acc] [cid copy]]
                                (let [d (owner (:page-id copy) (:id copy))]
                                  (if (and (some? d) (not= d cid) (contains? components d)
                                           (seq (::by-shape copy)))
                                    (let [merged (merge-main-changes (get changes d) (::by-shape copy))]
                                      ;; the cascade is recorded even when the
                                      ;; source already synced the nested copy
                                      ;; there; `d` is summarized again only
                                      ;; when its changes grew
                                      [(assoc changes d merged)
                                       (update casc d merge-main-changes (::by-shape copy))
                                       (update via d #(or % cid))
                                       (cond-> next (not= merged (get changes d)) (conj d))])
                                    acc)))
                              [changes casc via #{}]
                              (for [cid (sort pending) copy (get copies cid)] [cid copy]))]
                  (recur next copies changes casc via (inc round)))))]
        (->> copies
             (map (fn [[cid copies]]
                    (let [{cname :name :keys [main-instance-id main-instance-page]} (get components cid)
                          own (keys (get direct cid))]
                      (cond-> {:component-id   cid
                               :component-name cname
                               :main-id        main-instance-id
                               :main-page-id   main-instance-page
                               :copies         copies}
                        ;; changes only on the nested copies the cascade reached
                        (and (contains? via cid)
                             (every? #(contains? (get cascaded cid) %) own))
                        (assoc :via (get via cid))))))
             (sort-by (juxt :component-name (comp str :component-id)))
             (vec))))))

(defn- doc-copies
  "One `:copies` entry (`component-copies`) named after the documents
  rather than the comparison roles (see `doc-sides`)."
  [entry]
  (update entry :copies
          (partial mapv (fn [copy]
                          (-> copy
                              (update :keeps update-vals flip-doc)
                              (update :token-slots update-vals flip-decision))))))

(defn- conflict-sync-keys
  "The sync groups and token slots the `:changed-attrs` of a shape
  conflict drive: what a copy following the shape takes from the
  conflict's resolution."
  [{:keys [shape-type changed-attrs]}]
  (into #{}
        (mapcat (fn [[attr {:keys [source branch]}]]
                  (case attr
                    :shapes         [:shapes-group]
                    :applied-tokens (filter #(not= (get source %) (get branch %))
                                            (set/union (set (keys source)) (set (keys branch))))
                    (some-> (ctk/resolve-sync-group shape-type attr) vector))))
        changed-attrs))

(defn- with-copies-affected
  "A decorated conflict (`decorate-entry`) on a shape of a component's
  main, its main instance or a shape inside it, with the number of the
  component's copies `copies` (`component-copies`) lists that follow
  the shape in a sync group or token slot the conflict drives
  (`conflict-sync-keys`): the copies its resolution reaches through the
  sync. A copy keeping an override of every one of them, on either
  side, is not reached."
  [copies {:keys [kind id component-id] :as entry}]
  (if (and (= :shape kind) (some? component-id))
    (let [driven   (conflict-sync-keys entry)
          reached? (fn [copy] (some #(contains? driven (second %))
                                    (filter #(= id (first %)) (::followed copy))))]
      (assoc entry :copies-affected
             (or (some #(when (= component-id (:component-id %))
                          (count (filter reached? (:copies %))))
                       copies)
                 0)))
    entry))

;; --- Cycles a merge closes ---
;;
;; The editor refuses a token alias or a component nesting that closes a
;; cycle, one edit at a time. Two sides can each make one valid edit whose
;; union closes one, so the comparison checks the candidate the clean
;; changes build and reports each entity the merge writes into a cycle as
;; an `:unsupported` entry naming the entities that close it with it:
;; `compute-changes` then refuses the integration. A cycle either side
;; already reached from that entity is not the merge's doing and is left
;; alone.

(defn- merged-index
  "The id->value index the clean changes build: `ours`' additions,
  modifications and deletions applied to `theirs`, which keeps its own
  value wherever it changed the entity too."
  [base theirs ours]
  (reduce (fn [acc id]
            (let [in-b? (contains? base id)
                  in-o? (contains? ours id)
                  b     (get base id)]
              (cond
                (and in-b? in-o? (= b (get ours id))) acc
                ;; `theirs` changed it as well: its value stays
                (not= [in-b? b] [(contains? theirs id) (get theirs id)]) acc
                in-o? (assoc acc id (get ours id))
                :else (dissoc acc id))))
          (or theirs {})
          (into (set (keys base)) (keys ours))))

(defn- lib-sets
  "`[set-id token-id->token]` per set of `lib`, in set order."
  [lib]
  (mapv (fn [sid] [sid (lib-tokens-by-id lib sid)]) (lib-set-order lib)))

(defn- tokens-by-name
  "name -> token over `sets` (`lib-sets`), each token carrying its
  `::set-id`. A later set wins a name, as `ctob/get-all-tokens-map`
  resolves it."
  [sets]
  (into {}
        (for [[sid tokens] sets
              token        (vals tokens)]
          [(:name token) (assoc token ::set-id sid)])))

(defn- token-cycles
  "One `:token-cycle` entry per token the merge writes from which the
  candidate library reaches an alias cycle that neither side reaches
  from it: the check the token editor runs on every token it writes
  (`cfo/token-circular-reference?`). The entry names the token and the
  one that closes the cycle."
  [base theirs ours]
  (let [bl         (:tokens-lib base)
        tl         (:tokens-lib theirs)
        ol         (:tokens-lib ours)
        their-sets (lib-sets tl)
        their-ids  (lib-set-ids tl)
        merged     (mapv (fn [sid]
                           [sid (merged-index (lib-tokens-by-id bl sid)
                                              (lib-tokens-by-id tl sid)
                                              (lib-tokens-by-id ol sid))])
                         (into (lib-set-order tl) (remove their-ids) (lib-set-order ol)))
        candidate  (tokens-by-name merged)
        their-tks  (tokens-by-name their-sets)
        our-tks    (tokens-by-name (lib-sets ol))
        their-idx  (into {} their-sets)
        named      (fn [token] {:id (:id token) :set-id (::set-id token) :name (:name token)})]
    (->> (for [[sid tokens] merged
               [id token]   tokens
               :when (not= token (get-in their-idx [sid id]))
               :let  [tname  (:name token)
                      closer (cfo/token-circular-reference? candidate tname)]
               :when (and (some? closer)
                          (nil? (cfo/token-circular-reference? their-tks tname))
                          (nil? (cfo/token-circular-reference? our-tks tname)))]
           {:kind   :token-cycle
            :status :unsupported
            :id     id
            :set-id sid
            :label  (str/join ", " [tname closer])
            :tokens [(named (assoc token ::set-id sid)) (named (get candidate closer))]})
         (sort-by :label)
         (vec))))

(defn- main-nests
  "The copies the main of component `id` holds in `data`, as
  `[shape-id component-id]` pairs: every shape under its main instance
  that is an instance itself."
  [data id]
  (let [{:keys [main-instance-id main-instance-page deleted]} (get-in data [:components id])
        objects (get-in data [:pages-index main-instance-page :objects])]
    (if (or deleted (not (contains? objects main-instance-id)))
      #{}
      (into #{}
            (keep (fn [sid]
                    (when-let [cid (get-in objects [sid :component-id])]
                      [sid cid])))
            (rest (subtree-ids objects main-instance-id))))))

(defn- reachable
  "The nodes `succ` leads to from `start`; `start` is among them only
  when a path leads back to it."
  [succ start]
  (loop [pending (vec (succ start)) seen #{}]
    (if-let [n (peek pending)]
      (if (contains? seen n)
        (recur (pop pending) seen)
        (recur (into (pop pending) (succ n)) (conj seen n)))
      seen)))

(defn- component-cycles
  "One `:component-cycle` entry per component whose main the merge writes
  and which the candidate nests inside itself through the copies the
  mains hold, when neither side does. The entry names every component on
  that cycle, the written one first.

  The editor's guard (`cfh/components-nesting-loop?`) compares one moved
  subtree with the parents it lands under, which works because the
  copies it moves already hold their nested copies. A copy one side made
  holds none of the nesting the other side added to its component, so
  the candidate is checked on the nesting relation between components
  instead. Its edges are the copies each main holds, merged three ways.
  `only-pages` bounds the mains `ours` can change, as in `compute-merge`."
  [base theirs ours only-pages]
  (let [nests     (fn [data] (memoize #(main-nests data %)))
        b         (nests base)
        t         (nests theirs)
        o         (nests ours)
        succ      (fn [f] (memoize #(into #{} (map second) (f %))))
        merged    (succ (fn [id]
                          (let [bn (b id) tn (t id) on (o id)]
                            (set/union (set/intersection tn on)
                                       (set/difference tn bn)
                                       (set/difference on bn)))))
        theirs'   (succ t)
        ours'     (succ o)
        on-cycle? (fn [f id] (contains? (reachable f id) id))
        named     (fn [id] {:id id :name (some #(get-in % [:components id :name]) [ours theirs base])})]
    (->> (keys (:components ours))
         (filter (fn [id]
                   (and (or (nil? only-pages)
                            (contains? only-pages (get-in ours [:components id :main-instance-page])))
                        (not= (b id) (o id))
                        (on-cycle? merged id)
                        (not (on-cycle? theirs' id))
                        (not (on-cycle? ours' id)))))
         (map (fn [id]
                (let [others     (->> (disj (reachable merged id) id)
                                      (filter #(contains? (reachable merged %) id))
                                      (map named)
                                      (sort-by :name))
                      components (into [(named id)] others)]
                  {:kind       :component-cycle
                   :status     :unsupported
                   :id         id
                   :label      (str/join ", " (map :name components))
                   :components components})))
         (sort-by :label)
         (vec))))

(defn- compute-merge*
  "The comparison itself. Both arities of `compute-merge` land here rather
  than one delegating to the other through the var, so that a test which
  counts engine calls counts comparisons and not dispatches."
  [base source branch dir only-pages copies?]
  (let [update?  (= dir :source->branch)
        [theirs ours] (if update? [branch source] [source branch])
        results  [(three-way-entities (strip-modified-at (:colors base))
                                      (strip-modified-at (:colors theirs))
                                      (strip-modified-at (:colors ours))
                                      {:kind :color})
                  (three-way-entities (strip-modified-at (:typographies base))
                                      (strip-modified-at (:typographies theirs))
                                      (strip-modified-at (:typographies ours))
                                      {:kind :typography})
                  (three-way-entities (strip-modified-at (:components base))
                                      (strip-modified-at (:components theirs))
                                      (strip-modified-at (:components ours))
                                      {:kind :component})
                  (three-way-entities (:media base) (:media theirs) (:media ours)
                                      {:kind :media})
                  ;; file-level plugin data and options: kinds of their own,
                  ;; or a branch that changes only them merges as a no-op
                  (three-way-entities (flatten-plugin-data (:plugin-data base))
                                      (flatten-plugin-data (:plugin-data theirs))
                                      (flatten-plugin-data (:plugin-data ours))
                                      {:kind :file-plugin})
                  (three-way-entities (file-options base) (file-options theirs) (file-options ours)
                                      {:kind :file-option})
                  ;; the tokens source: a kind of its own, compared raw
                  (let [ids (self-ids base theirs ours)]
                    (three-way-entities (tokens-source base ids) (tokens-source theirs ids)
                                        (tokens-source ours ids)
                                        {:kind :tokens-source}))
                  (diff-pages base theirs ours only-pages dir)
                  (diff-tokens base theirs ours)]
        {:keys [changes conflicts]} (merge-results results)
        ;; the engine reports `ours`' changes against `theirs` and labels
        ;; those roles `:source`/`:branch`; the summary names the DOCUMENTS,
        ;; so `:source->branch` (theirs=branch, ours=source) is renamed here
        ;; (see `doc-sides`)
        changes   (-> (if update? (mapv doc-sides changes) changes)
                      ;; the cycles the candidate closes, named after no side
                      (into (token-cycles base theirs ours))
                      (into (component-cycles base theirs ours only-pages)))
        conflicts (if update? (mapv doc-sides conflicts) conflicts)
        ;; every entry carries its `change-key` and, where it has one, its
        ;; owning component: the compare panel selects and groups by them
        decorate  (partial decorate-entry [ours theirs base])
        ;; the copies the integration syncs, named after the documents
        ;; like the entries; only on request, since it scans every page
        copies    (when copies?
                    (cond->> (or (component-copies base theirs ours only-pages) [])
                      update? (mapv doc-copies)))
        changes   (mapv decorate changes)
        conflicts (cond->> (mapv decorate conflicts)
                    copies? (mapv (partial with-copies-affected copies)))]
    (cond-> {:changes   changes
             :conflicts conflicts
             ;; the tree-shape policies act per direction (`tree-modes`), so
             ;; `compute-changes` needs to know which one this summary is
             :dir       dir
             ;; a `:settled` entry is no change: it counts nowhere
             :stats     {:added     (count (filterv #(= :added (:status %)) changes))
                         :modified  (count (filterv #(= :modified (:status %)) changes))
                         :deleted   (count (filterv #(= :deleted (:status %)) changes))
                         :conflicts (count conflicts)}}
      copies?
      (assoc :copies (mapv (fn [entry]
                             (update entry :copies
                                     (partial mapv #(dissoc % ::followed ::by-shape))))
                           copies)))))

(defn compute-merge
  "Compute the three-way diff between the merge `base`, `source` and
  `branch` file `:data`. Returns:

    {:changes   [<change descriptor> ...]   ; clean, branch -> source
     :conflicts [<conflict descriptor> ...] ; need resolution
     :stats     {:added n :modified n :deleted n :conflicts n}
     :copies    [<component copies> ...]}  ; with `:copies? true` only

  Every entry names the two DOCUMENTS, whatever `dir`: `:source` carries
  the source's value, `:branch` the branch's, and each `:changed-attrs`
  pair (`attribute -> {:source v :branch v}`) says the same. The two
  delete reasons do not flip with `dir` either: `:delete-modify` names the
  branch's deletion against the source's modification, `:modify-delete`
  the branch's modification against the source's deletion. The `:changes`
  do follow `dir`: `:branch->source` reports the branch's outgoing
  changes, `:source->branch` the source's incoming ones.

  `opts` may carry `:copies? true`, which adds `:copies` and each
  conflict's `:copies-affected` (below): the scan it takes reads every
  page of the target, so the callers that only count leave it out.

  `opts` may carry `:only-pages`, a set of page ids the page passes are
  bounded to. It is sound exactly when `ours` cannot differ from `base`
  outside that set, because then no page outside it can carry an
  `ours`-side change and no page outside it can hold a conflict, which
  needs one. A branch whose op log touches only those pages satisfies
  that by construction, since its state IS the base plus that log. It is
  NOT sound for the direction that reports the source's changes, and passing it
  there would hide them.

  The `:tokens-lib` is diffed as well (`diff-tokens`), so token changes
  are reported here with their own kinds. The file's tokens source is
  reported under kind `:tokens-source`, entity id `:tokens-source`.

  A token alias or a component nesting that the clean changes close into
  a cycle neither side holds is reported among `:changes` as an
  `:unsupported` entry per entity the merge writes into it, kind
  `:token-cycle` with `:tokens` or `:component-cycle` with `:components`
  (`[{:id .. :name ..}]`, the written one first). `compute-changes`
  refuses those kinds, so the user breaks the cycle on one side first.

  A shape the comparing side moved under a shape the other side holds
  inside the moved one's own subtree, because the other side moved a
  shape on that path, cannot take both moves: the result would hold it
  inside itself. Such crossing moves are one `:modify-modify` conflict on
  the moved shape, with no `:changed-attrs`, that names the shapes whose
  moves cross it in `:subtree-edits` (`[{:id .. :label ..}]`). Each
  resolution leaves all of them where the chosen document has them, and
  the conflict takes the comparing side's other edits of the moved shape
  with it: that shape has no clean change of its own.

  A component copy both sides changed is settled per attr by the copy
  rule (see `copy-conflict-sides`): only the attrs both sides overrode
  by hand, and the ones outside every sync group, stay in its conflict.
  Its `:applied-tokens` is settled one token attr at a time, and stays
  in the conflict, whole, while any token attr is open. A copy the rule
  settles entirely leaves `:conflicts`, and comes back as a `:modified`
  change over the attrs the source overrode, which the merge takes from
  it, or as a `:settled` entry when the source overrode none. Every
  entry the rule touched carries `:settled`:

    {:attrs            {attr {:side s :reason r}}
     :token-slots      {token-attr {:side s :reason r}}
     :open-attrs       #{attr}        ; the user's choice decides these
     :open-token-slots #{token-attr}}

  with `r` one of `:follows-component` (no side overrode it: the target
  keeps its value until the sync sets the component's, so `s` names the
  target), `:override-source` and `:override-branch`. `:applied-tokens`
  shows through its slots, and is among `:open-attrs` exactly when a
  slot is open. A `:settled` entry applies nothing: it counts
  in no `:stats`, `compute-changes` and `nothing-to-merge?` ignore it,
  and excluding it excludes nothing (`settled?`).

  `:copies` lists, per local component the sync after the integration
  updates, the copies the target holds after it and how each takes the
  change, ordered by component name. That is every component whose main
  the source changes in a way a copy syncs, and every component whose
  main holds a copy of one that follows it (the cascade `sync-copies`
  runs), the latter with `:via`, the component it follows through, when
  the source changed nothing else in its main. A copy nested inside
  another copy shows under the outer copy's component:

    {:component-id id :component-name n :main-id id :main-page-id id
     :via id                                ; cascade only
     :copies [{:id id :page-id id :label l
               :follows     #{group}       ; take the merged component's
               :keeps       {group side}   ; keep an override
               :token-slots {token-attr {:side s :reason r}}}]}

  A token slot that follows the component names the target as its side,
  as in `:settled`; one both sides override has side `:open`, reason
  `:override-both`. A conflict on a shape of a component's main (its
  main instance or a shape inside it) carries `:copies-affected`, the
  number of the component's listed copies that follow that shape in a
  sync group or token slot the conflict's attrs drive: a copy keeping
  its override there, on either side, does not take the resolution."
  ([base source branch dir] (compute-merge* base source branch dir nil false))
  ([base source branch dir {:keys [only-pages copies?]}]
   (compute-merge* base source branch dir only-pages (true? copies?))))

(defn settled?
  "True for a summary entry that only shows a copy the copy rule settled
  entirely (`:status :settled`): it applies nothing, so no count, gate
  or selection treats it as a change."
  [entry]
  (= :settled (:status entry)))

(defn nothing-to-merge?
  "True when the summary carries change entries and `excluded` covers
  every one of them: the user selected nothing, so a merge would integrate
  nothing and the caller refuses with `:nothing-to-merge` instead (the
  check `files_branch.clj::merge-file-branch@2feb570d3f` made on the PoC's
  change list). A summary with no entries is NOT a refusal: there the
  merge is a clean no-op that closes the branch."
  [merge-summary excluded]
  (let [entries (remove settled? (concat (:changes merge-summary) (:conflicts merge-summary)))]
    (and (seq entries)
         (every? #(contains? excluded (change-key %)) entries))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; MERGE -> CHANGES (clean changes plus resolved conflicts)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

;; Kinds `compute-changes` can translate into change ops: every kind
;; `compute-merge` reports except the residual page attrs (`:page-attrs`)
;; and the cycles a merge closes (`:token-cycle`, `:component-cycle`),
;; which make the merge refuse rather than silently drop changes or write
;; the cycle.
(def ^:private mergeable-kinds
  #{:color :typography :media :shape :token :token-set :token-set-rename :token-set-order
    :token-theme :token-active-themes :token-active-sets
    :page :page-order :page-guide :page-flow :page-grid :page-plugin :component
    :file-plugin :file-option :tokens-source})

(defn unsupported-kinds
  "Set of change kinds present in `changes` that `compute-changes`
  cannot translate yet."
  [changes]
  (into #{} (comp (map :kind) (remove mergeable-kinds)) changes))

(defn- component-changes
  "The changes that turn the target's component row `t` (nil when the
  target lacks it) into the row `c`. `:add-component` and
  `:mod-component` write metadata and stored shapes, never the
  `:deleted` flag, so a deletion and a restore take their own change:

  - a deleted `c` is marked by `:del-component`. Over a live `t` that
    change stores the main instance's shapes from the page, which still
    holds them because component changes run before shape changes. A row
    the target lacks is added first, with the shapes `c` keeps for a
    restore, and `:del-component` leaves shapes a row already holds
    (`ctf/load-component-objects`);
  - a live `c` over a deleted `t` is undeleted by `:restore-component`,
    which drops the shapes the deleted row kept, before its metadata is
    written."
  [t c]
  (let [id  (:id c)
        row (dissoc c :deleted :objects)]
    (cond
      (and (:deleted c) (nil? t))
      (cond-> [(assoc row :type :add-component)]
        (some? (:objects c)) (conj {:type :mod-component :id id :objects (:objects c)})
        :always              (conj {:type :del-component :id id}))

      (:deleted c)
      [{:type :del-component :id id}]

      (nil? t)
      [(assoc row :type :add-component)]

      (:deleted t)
      [{:type :restore-component :id id :page-id (:main-instance-page c)}
       (assoc row :type :mod-component)]

      :else
      [(assoc row :type :mod-component)])))

(defn- flat-changes
  "Emit add/mod/del change maps for one flat id->value collection.

  Clean (non-conflicting) changes are always emitted. Conflicting
  entities are emitted only when `resolutions` selects `:branch` for that
  id (taking the branch side); `:source` (or absent) leaves the source untouched.
  The caller is responsible for refusing the merge while conflicts remain
  unresolved."
  [base theirs ours resolutions add-fn mod-fn del-fn]
  (reduce
   (fn [acc id]
     (let [b (get base id) t (get theirs id) o (get ours id)
           in-b? (contains? base id)
           in-t? (contains? theirs id)
           in-o? (contains? ours id)
           res   (get resolutions id)]
       (cond
         ;; present in all three
         (and in-b? in-o? in-t?)
         (cond (= o b) acc                          ; branch didn't touch
               (= t b) (conj acc (mod-fn id o))     ; source didn't touch, branch did
               (= o t) acc                          ; both reached same value
               (= res :branch) (conj acc (mod-fn id o)) ; modify/modify -> branch
               (map? res) (let [eff (merge-attrs t o res)] ; modify/modify -> per-attr
                            (if (= eff t) acc (conj acc (mod-fn id eff))))
               :else acc)

         ;; deleted in branch, still in source
         (and in-b? (not in-o?) in-t?)
         (cond (= b t) (conj acc (del-fn id))       ; clean delete
               (= res :branch) (conj acc (del-fn id)) ; delete/modify -> branch (delete)
               :else acc)

         ;; deleted in source, still in branch
         (and in-b? in-o? (not in-t?))
         (cond (= b o) acc                          ; clean (already gone in source)
               (= res :branch) (conj acc (add-fn id o)) ; modify/delete -> keep branch
               :else acc)

         ;; new in branch only
         (and (not in-b?) in-o? (not in-t?))
         (conj acc (add-fn id o))

         ;; added on both sides with different values (add/add)
         (and (not in-b?) in-o? in-t? (not= o t))
         (cond (= res :branch) (conj acc (mod-fn id o))
               (map? res) (let [eff (merge-attrs t o res)]
                            (if (= eff t) acc (conj acc (mod-fn id eff))))
               :else acc)

         :else acc)))
   []
   (set/union (set (keys base)) (set (keys theirs)) (set (keys ours)))))

(def ^:private structural-set-attrs
  "Attrs NOT expressible as a plain `:set` op: containment/order are applied
  via `:mov-objects` and add/del object changes, so setting their raw values
  would corrupt the tree (leave shapes loose / duplicated)."
  #{:shapes :parent-id :frame-id})

(def ^:private shape-geometry-attrs
  "Attrs whose change invalidates the geometry caches (`:selrect`/`:points`),
  which must then follow the winning side (see `shape-resolved-ops`)."
  #{:x :y :width :height :rotation :transform :transform-inverse :flip-x :flip-y})

(defn- shape-set-ops
  "`:set` operations for the attrs that differ between the source and branch
  shape (FULL maps, so geometry caches ride along), excluding the
  structural ones (see `structural-set-attrs`)."
  [t o]
  (->> (shallow-attr-diff t o)
       (into [] (comp (remove (fn [[k _]] (contains? structural-set-attrs k)))
                      (map (fn [[k {:keys [branch]}]] {:type :set :attr k :val branch}))))))

(def ^:private shape-geometry-group
  "The attrs a per-attr resolution takes from one side together: the
  geometry attrs and what derives from them (the caches and
  `:proportion`). Taking `:x` from one side and `:width` from the other
  writes a shape neither side drew, with caches that agree with neither."
  (into shape-geometry-attrs [:proportion :selrect :points]))

(defn- coupled-sides
  "Side per attr that differs between the STRIPPED source and branch
  shapes `t` and `o` under the per-attr resolution `res`, with each
  derived attr moved to the side of the attrs it derives from. The
  geometry group (`shape-geometry-group`) resolves as one: from the
  branch when the resolution takes any of its attrs from the branch,
  from the source otherwise. A text's `:position-data` follows its
  `:content`, or the geometry when both sides hold the same content."
  [t o res]
  (let [diff      (shallow-attr-diff t o)
        sides     (into {} (map (fn [k] [k (attr-side res k)])) (keys diff))
        geom      (filter shape-geometry-group (keys diff))
        geom-side (when (seq geom)
                    (if (some #(= :branch (get sides %)) geom) :branch :source))
        sides     (reduce #(assoc %1 %2 geom-side) sides geom)
        pd-side   (or (get sides :content) geom-side)]
    (cond-> sides
      (and (some? pd-side) (contains? diff :position-data))
      (assoc :position-data pd-side))))

(defn- moved-only?
  "True when the shapes `from` and `to` differ in the geometry attrs
  `geom` by a move alone, with numeric coordinates on both."
  [from to geom]
  (and (every? #{:x :y} geom)
       (number? (:x from)) (number? (:y from))
       (number? (:x to)) (number? (:y to))))

(defn- resolved-position-data
  "`:position-data` of a text whose attrs come from the sides `sides`
  (see `coupled-sides`): the layout of the side its content comes from.
  When the geometry comes from the other side and differs from it only
  by a move, the layout moves along, as the editor moves it; any other
  geometry change needs a text layout, which the merge cannot run (see
  `stale-text?`)."
  [t-full o-full sides]
  (let [content-side (get sides :position-data)
        geom         (filter shape-geometry-group (keys sides))
        geom-side    (some sides geom)
        from         (if (= :branch content-side) o-full t-full)
        to           (if (= :branch geom-side) o-full t-full)
        pd           (:position-data from)]
    (if (and (some? geom-side)
             (not= content-side geom-side)
             (moved-only? from to geom))
      (gsh/move-position-data pd (gpt/point (- (:x to) (:x from)) (- (:y to) (:y from))))
      pd)))

(defn- stale-text?
  "True when the text resolved from the STRIPPED source and branch
  shapes `t` and `o` under the per-attr resolution `res` takes its
  content from one side and a geometry that differs by more than a move
  from the other (see `coupled-sides`). Its words were measured for the
  content side's box: a resize, rotation, or flip from the other side
  leaves `:position-data` stale, and so does an auto-sized text's
  `:width` or `:height`, which the geometry group resolves with the
  position. The JVM has no text layout, so the editor has to measure
  the text again."
  [t o t-full o-full res]
  (and (cfh/text-shape? t-full)
       (let [sides        (coupled-sides t o res)
             content-side (get sides :content)
             geom         (filter shape-geometry-group (keys sides))
             geom-side    (some sides geom)]
         (and (some? content-side)
              (some? geom-side)
              (not= content-side geom-side)
              (not (moved-only? (if (= :branch content-side) o-full t-full)
                                (if (= :branch geom-side) o-full t-full)
                                geom))))))

(defn- shape-resolved-ops
  "`:set` ops for a per-attr conflict resolution: the classification attrs
  (stripped maps) the user resolved to `:branch`, valued from the FULL
  branch shape, with each derived attr kept with the attrs it derives
  from (see `coupled-sides`). When the geometry comes from the branch,
  the geometry caches (`:selrect`/`:points`) are appended from the branch
  shape so position and caches stay consistent. A text's
  `:position-data` is written whenever its resolved value (see
  `resolved-position-data`) differs from the source's."
  [t-stripped o-stripped t-full o-full res]
  (let [sides  (coupled-sides t-stripped o-stripped res)
        chosen (into []
                     (keep (fn [[k side]]
                             (when (and (= :branch side)
                                        (not= :position-data k)
                                        (not (contains? structural-set-attrs k)))
                               k)))
                     sides)
        ops    (mapv (fn [k] {:type :set :attr k :val (get o-full k)}) chosen)
        ops    (if (some shape-geometry-attrs chosen)
                 (into ops
                       (keep (fn [k]
                               (when (not= (get t-full k) (get o-full k))
                                 {:type :set :attr k :val (get o-full k)})))
                       [:selrect :points])
                 ops)
        pd     (when (contains? sides :position-data)
                 (resolved-position-data t-full o-full sides))]
    (if (and (contains? sides :position-data)
             (not= pd (:position-data t-full)))
      (conj ops {:type :set :attr :position-data :val pd})
      ops)))

(defn- page-move-changes
  "Emit `:mov-objects` for EXISTING shapes the branch reparented to a
  different container, when the branch wins (the source left the shape untouched,
  or the conflict was resolved to `:branch`). Reparenting cannot be applied
  as a `:set :parent-id` op — that only rewrites the attribute and leaves
  the shape loose in its old parent, duplicated by file repair.
  `sbo`/`sto` are the STRIPPED base/source objects (see `strip-shapes`), used
  for the \"source untouched\" check so derived-attr churn on the source does not
  block a branch reparent.

  A move that crosses moves of the target (`crossed`, see
  `crossed-moves`) travels only when its conflict is resolved to
  `:branch`, and then the shapes whose moves cross it go back to where
  the branch has them, shallower first, so no move lands inside the
  shape it carries."
  [to oo sbo sto resolutions crossed page-id]
  (let [wins?    (fn [id] (= :branch (attr-side (get resolutions id) :parent-id)))
        restored (crossing-restores crossed resolutions)]
    (->> (keys oo)
         (keep (fn [id]
                 (let [t (get to id)
                       o (get oo id)]
                   (when (and (some? t)                          ; exists on both sides
                              (not= id uuid/zero)
                              (cond
                                (contains? crossed id)  (wins? id)
                                (contains? restored id) true
                                :else                   (or (= (get sbo id) (get sto id)) ; source untouched -> branch wins
                                                            (wins? id))))
                     (let [new-parent (:parent-id o)]
                       (when (not= new-parent (:parent-id t))     ; reparented
                         {:id id
                          :parent-id new-parent
                          :index (index-of (get-in oo [new-parent :shapes]) id)
                          :depth (shape-depth oo id)}))))))
         (sort-by :depth)
         (mapv (fn [{:keys [id parent-id index]}]
                 {:type :mov-objects
                  :page-id page-id
                  :parent-id parent-id
                  :index index
                  :shapes [id]
                  :ignore-touched true})))))

(defn- reorder-ops
  "`:mov-objects` operations that make the parent's children follow
  `order-o` (the source's order) among the shapes the target keeps. The
  target's other children keep their slots; each shape out of place is
  moved, one at a time, to the slot its relative order demands."
  [to order-o page-id id]
  (let [keep   (set order-o)
        cur0   (vec (get-in to [id :shapes]))
        slots  (into [] (keep-indexed (fn [i x] (when (contains? keep x) i))) cur0)
        ;; the target's children with the shared ones in the source's
        ;; order: the slots the shared shapes sit in, filled left to right
        wanted (loop [src slots [x & xs] order-o out (vec cur0)]
                 (if (or (nil? x) (empty? src))
                   out
                   (recur (rest src) xs (assoc out (first src) x))))]
    (loop [i 0 cur cur0 out []]
      (if (>= i (count wanted))
        out
        (let [x (nth wanted i)
              j (index-of cur x)]
          (if (or (nil? j) (= i j))
            (recur (inc i) cur out)
            (recur (inc i)
                   (d/insert-at-index cur i [x])
                   (conj out {:type :mov-objects :page-id page-id
                              :parent-id id :index i :shapes [x]
                              :ignore-touched true}))))))))

(defn- page-reorder-changes
  "`:mov-objects` operations for the same-parent reorders (`reorders`)
  the source wins: its order is the entry's `:ours`, or it resolved the
  parent to `:branch`/`{:shapes :branch}`. Applied before everything
  else, on the tree as the target has it."
  [to _oo sbo sto reorders resolutions page-id]
  (into []
        (mapcat (fn [[id {:keys [ours]}]]
                  (let [res (get resolutions id)]
                    (when (and (contains? to id)
                               (or (= (get sbo id) (get sto id))
                                   (= :branch (attr-side res :shapes))))
                      (reorder-ops to ours page-id id)))))
        reorders))

(defn- placement
  "Where the merge creates the added shape `id`: its parent, its frame
  and the index it takes among that parent's children. `lost-mode` is
  the `:lost` alternative (`tree-modes`).
  An orphan — a shape whose parent the result lacks, its `lost-root`
  deleted — is created at the slot its lost root has under the nearest
  ancestor the result keeps (`:reparent-to-ancestor`), at that slot but
  on the page root (`:page-root`, `:refuse`), or not at all (`:cascade`,
  which never calls this). Children of a placed shape keep their place
  under it."
  [oo to all-adds lost-mode root-id id]
  (let [o       (get oo id)
        host    (:parent-id o)
        anchor  (loop [cur host n (count oo)]
                  (cond
                    (root-id? cur)                          root-id
                    (or (contains? to cur) (contains? all-adds cur)) cur
                    (neg? n)                                root-id
                    :else                                   (recur (:parent-id (get oo cur)) (dec n))))
        orphan? (not= anchor host)
        chain   (when orphan?
                  ;; the direct child of `anchor` on `id`'s ancestry
                  (loop [cur host n (count oo)]
                    (if (or (root-id? cur) (= anchor (:parent-id (get oo cur))))
                      cur
                      (recur (:parent-id (get oo cur)) (dec n)))))
        to-root? (and orphan? (contains? #{:page-root :refuse} lost-mode))
        parent   (if to-root? root-id anchor)
        index    (if orphan?
                   (if to-root?
                     (index-of (get-in oo [host :shapes]) id)
                     (+ (or (index-of (get-in oo [anchor :shapes]) chain) 0)
                        (or (index-of (filterv #(contains? all-adds %)
                                               (get-in oo [chain :shapes]))
                                      id)
                            0)))
                   (index-of (get-in oo [host :shapes]) id))]
    {:parent parent
     :frame  (cond
               (root-id? parent)      uuid/zero
               (= :frame (:type (get oo parent))) parent
               :else                  (or (:frame-id (get oo parent)) uuid/zero))
     :index  index
     :depth  (if orphan?
               (inc (shape-depth oo anchor))
               (shape-depth oo id))}))

(defn- expand-relocations
  "Where the target's shapes move when the merge deletes a container out
  from under them (`:dropped` `:expand`/`:page-root`): out of each
  container the source deleted, to its slot in the nearest ancestor the
  target keeps (`:expand`) or to the page root (`:page-root`). Shapes
  whose target parent another relocated shape is travel with it.
  Returns {container {:parent p :index i :depth d :shapes [...]}}."
  [to deleted root-id mode]
  (let [anchor   (fn [f]
                   (loop [cur (:parent-id (get to f)) n (count to)]
                     (cond
                       (root-id? cur)             root-id
                       (not (contains? deleted cur)) cur
                       (neg? n)                   root-id
                       :else                      (recur (:parent-id (get to cur)) (dec n)))))
        lift?    (fn [id]
                   (and (contains? to id)
                        (not (contains? deleted id))
                        (contains? deleted (:parent-id (get to id)))))
        lift-all? (fn [id] (and (contains? to id) (not (contains? deleted id))))
        groups   (into {}
                       (keep (fn [f]
                               (let [ids (into [] (filter lift-all?) (rest (preorder-ids to f)))]
                                 ;; only shapes whose own parent is gone need
                                 ;; lifting; the others travel with them
                                 (when-let [ids (seq (filter lift? ids))]
                                   [f (vec ids)]))))
                       (source-deleted-roots to deleted))]
    (persistent!
     (reduce-kv (fn [acc f ids]
                  (let [p (if (= :page-root mode) root-id (anchor f))
                        i (index-of (get-in to [(:parent-id (get to f)) :shapes]) f)]
                    (assoc! acc f {:parent p
                                   :index  i
                                   :depth  (if (= p root-id) 0 (inc (shape-depth to p)))
                                   :shapes ids})))
                (transient {})
                groups))))

(defn- move-changes
  "`:mov-objects` for the shapes `moves` relocates. Groups landing in the
  same parent at the same slot (an expand out of nested containers) are
  merged, so the group keeps one contiguous slot."
  [moves page-id]
  (->> moves
       (sort-by (fn [[_ {:keys [depth]}]] depth))
       (reduce (fn [out [_ {:keys [parent index shapes]}]]
                 (let [k [parent index]
                       g [k {:parent parent :index index :shapes (vec shapes)}]]
                   (if-let [prev (peek out)]
                     (if (= k (key prev))
                       (conj (pop out) [k (update (val prev) :shapes into shapes)])
                       (conj out g))
                     (conj out g))))
               [])
       (map (fn [[_ {:keys [parent index shapes]}]]
              {:type :mov-objects :page-id page-id :parent-id parent
               :index index :shapes (vec shapes) :ignore-touched true}))
       (vec)))

(defn- written-shape-ids
  "Ids of the shapes the page's `changes` write, and of the parents they
  add a shape to, take one from, or delete one from, as the target `to`
  has them."
  [to changes]
  (into #{}
        (comp (mapcat (fn [{:keys [type id parent-id shapes]}]
                        (case type
                          (:mod-obj :del-obj) [id (:parent-id (get to id))]
                          :add-obj            [id parent-id]
                          :mov-objects        (into [parent-id]
                                                    (mapcat (fn [sid] [sid (:parent-id (get to sid))]))
                                                    shapes)
                          nil)))
              (remove nil?))
        changes))

(defn- subtree-touched?
  "True when the side holding the objects `so` (stripped: `sso`) changed
  a shape of the subtree of `id`, as that side or the base `bo`
  (stripped: `sbo`) has it: added it, deleted it, edited it, or gave it
  other children."
  [bo sbo so sso id]
  (some (fn [sid]
          (or (not= (:shapes (get bo sid)) (:shapes (get so sid)))
              (let [b (get sbo sid) s (get sso sid)]
                (and (not= b s) (not= (strip-nil-attrs b) (strip-nil-attrs s))))))
        (into (set (subtree-ids so id)) (subtree-ids bo id))))

(defn- stale-containers
  "The groups, booleans, and layouts above the shapes the page's
  `changes` write whose subtree both sides changed, or whose subtree, on
  either side, holds a shape the exclusion left at the target's value
  (`kept`). Each side's derived values (group bounds, a boolean's path,
  a layout's child positions) then describe that side's children and
  not the merged ones. A container only one side changed under keeps
  that side's values, which the merge carries along with the children.

  Returns `{:groups [ids..] :layouts [ids..]}`, each sorted."
  [bo to oo sbo sto soo kept changes]
  (let [shape-of   (fn [id] (or (get to id) (get oo id)))
        candidates (into #{}
                         (mapcat (fn [id]
                                   (cons id (concat (cfh/get-parent-ids to id)
                                                    (cfh/get-parent-ids oo id)))))
                         (written-shape-ids to changes))
        container? (fn [id]
                     (let [shape (shape-of id)]
                       (or (cfh/group-shape? shape) (cfh/bool-shape? shape) (ctl/any-layout? shape))))
        stale?     (fn [id]
                     (and (or (subtree-touched? bo sbo to sto id)
                              (some kept (subtree-ids to id))
                              (some kept (subtree-ids oo id)))
                          (subtree-touched? bo sbo oo soo id)))
        stale      (into [] (comp (filter container?) (filter stale?)) candidates)
        layout?    (fn [id] (ctl/any-layout? (shape-of id)))]
    {:groups  (vec (sort (remove layout? stale)))
     :layouts (vec (sort (filter layout? stale)))}))

(defn- page-shape-changes
  "Changes for one page's shapes under `dir`, with the tree-shape
  policies (`tree-modes`) applied on top of `flat-changes`:
  `:same-parent-reorder` reorders emit `:mov-objects`; `:lost` places or
  restores the source's shapes under a container the target deleted; and
  `:dropped` lifts the target's shapes out of a container the source
  deleted before it goes. The order is reorders, relocations,
  evacuations, add/mod/del, moves: a relocation may depend on a new
  container and a move on a new parent, and a shape moved out of a
  container the merge deletes must leave it before the delete.
  Returns `{:changes [...] :unsupported #{entries..} :stale-layouts
  [ids..] :stale-texts [ids..]}`: the `:refuse` alternatives report
  `:shape-orphan` entries naming the container instead of a placement
  the merge cannot honour. The groups and booleans whose subtree both
  sides changed (see `stale-containers`) get their bounds derived again
  by a closing `:reg-objects`. The layouts in the same case are named in
  `:stale-layouts`, because the JVM cannot lay out a flex frame: the
  editor has to reflow them. The texts a per-attr resolution splits
  from their geometry are named in `:stale-texts` (see `stale-text?`),
  because the JVM cannot measure text either.

  `excluded` is the merge's exclusion set (see `change-key`). The ids it
  names get no change at all, and an excluded creation carries its whole
  source subtree out with it (see `drop-ids`), so nothing the pass emits
  can reference a parent the merge does not create."
  [base theirs ours resolutions page-id dir excluded]
  (let [bo (get-in base [:pages-index page-id :objects] {})
        to (get-in theirs [:pages-index page-id :objects] {})
        oo (get-in ours [:pages-index page-id :objects] {})
        root-id uuid/zero
        modes   (tree-modes dir)
        {lost-mode :lost dropped-mode :dropped order-mode :order} modes
        snil=   (fn [a b] (= (strip-nil-attrs a) (strip-nil-attrs b)))
        {:keys [sbo sto soo reorders]} (classification-objects bo to oo)

        ;; Ids this pass must not touch: the ones the exclusion set names
        ;; (a clean change skipped, a conflict resolved to the target),
        ;; plus, under the dependents policy, every shape the source places
        ;; under an excluded creation — its added descendants and any
        ;; shape it reparented there ("an excluded addition leaves its
        ;; child shapes out"). The alternative policy, refusing the
        ;; exclusion and naming those shapes instead, stays documented;
        ;; this one is the working default because it keeps the tree sound
        ;; without a refusal round trip.
        own-drop (into #{}
                       (filter (fn [id]
                                 (contains? excluded (change-key {:kind :shape :page-id page-id :id id}))))
                       (set/union (set (keys bo)) (set (keys to)) (set (keys oo))))
        drop-ids (into own-drop
                       (mapcat (fn [id]
                                 (when (and (contains? oo id) (not (contains? to id)))
                                   (subtree-ids oo id))))
                       own-drop)
        keep?    (complement drop-ids)

        ;; a copy both sides changed takes, per attr, the side the copy
        ;; rule picks (`copy-conflict-sides`) and the user's resolution
        ;; only over the attrs the rule leaves open. Only the attr pass
        ;; reads these; moves and restores keep the user's entity choice
        shape-res (reduce (fn [acc id]
                            (if-let [sides (copy-conflict-sides (get sbo id) (get sto id) (get soo id)
                                                                (get to id) (get oo id))]
                              (assoc acc id (copy-resolution sides (get resolutions id)))
                              acc))
                          resolutions
                          (filter keep? (keys sbo)))

        ;; modifications + deletions (additions handled below, ordered)
        mod-del
        (->> (flat-changes (into {} (filter (fn [[id _]] (keep? id))) sbo)
                           (into {} (filter (fn [[id _]] (keep? id))) sto)
                           (into {} (filter (fn [[id _]] (keep? id))) soo)
                           shape-res
                           (fn [_ _] nil)
                           (fn [id _]
                             (let [res    (get shape-res id)
                                   t      (get to id)
                                   o      (get oo id)
                                   whole? (not (and (map? res)
                                                    (not= (get sto id) (get sbo id)))) ; genuine conflict -> per-attr
                                   ops    (if whole?
                                            (shape-set-ops t o)
                                            (shape-resolved-ops (get sto id) (get soo id) t o res))
                                   ;; a copy's tokens are merged slot by slot
                                   ;; (see `copy-resolution`)
                                   slots  (when-not whole? (::token-slots res))
                                   ops    (if (seq slots)
                                            (mapv (fn [op]
                                                    (if (= :applied-tokens (:attr op))
                                                      (assoc op :val (merged-tokens (:applied-tokens t)
                                                                                    (:applied-tokens o)
                                                                                    slots))
                                                      op))
                                                  ops)
                                            ops)
                                   ;; a copy keeps the overrides of the side
                                   ;; each attr comes from, never new ones
                                   ops    (if (or (ctk/in-component-copy? t) (ctk/in-component-copy? o))
                                            (copy-touched-ops ops (get bo id) t o whole? slots)
                                            ops)]
                               (when (seq ops)
                                 {:type :mod-obj :page-id page-id :id id :operations ops})))
                           (fn [id]
                             {:type :del-obj :page-id page-id :id id :ignore-touched true}))
             (filterv some?))

        ;; a copy whose values both sides agree on gets no change above,
        ;; but a side may have set or reset an override on it
        mod-del (into mod-del
                      (copy-touched-changes bo to oo
                                            (remove (into #{} (keep (fn [{:keys [type id]}]
                                                                      (when (= :mod-obj type) id)))
                                                          mod-del)
                                                    (filter keep? (keys sbo)))
                                            page-id))

        ;; the ids the merge deletes. `:dropped :conflict` resolved to
        ;; `:source` keeps the container's whole subtree as the target has
        ;; it, so no delete inside it is emitted
        deleted (into #{} (keep (fn [{:keys [type id]}]
                                  (when (= :del-obj type) id)))
                      mod-del)
        dropped-roots (when (contains? #{:conflict :expand :page-root :refuse} dropped-mode)
                        (source-deleted-roots to deleted))
        kept    (when (= :conflict dropped-mode)
                  (into #{} (mapcat #(preorder-ids to %))
                        (filter #(= :source (get resolutions %)) dropped-roots)))
        mod-del (if (seq kept)
                  (filterv (fn [{:keys [type id]}]
                             (not (and (= :del-obj type) (contains? kept id))))
                           mod-del)
                  mod-del)

        ;; `:lost`: the source's shapes under a container the target
        ;; deleted — its additions, its changes to deleted shapes, and
        ;; the shapes the target keeps that it moved there
        lost-pairs (into []
                         (keep (fn [id]
                                 (when (and (contains? oo id)
                                            (or (not (contains? bo id))
                                                (and (not (contains? to id))
                                                     (not (snil= (get sbo id) (get soo id))))))
                                   (when-let [r (lost-root bo to oo id)]
                                     [id r]))))
                         (filter keep? (keys oo)))
        lost-pairs (into lost-pairs (moves-into-deleted bo to oo (filter keep? (keys oo))))
        lost    (into {} lost-pairs)

        ;; the source's moves that cross moves of the target: the
        ;; conflict on the moved shape decides which side's placement
        ;; both take
        crossed (crossed-moves bo to oo (filter keep? (keys oo)))

        ;; the conflict on a crossing move's shape takes the source's
        ;; other edits of it along (see `crossed-move-pass`)
        mod-del  (filterv (fn [{:keys [type id]}]
                            (not (and (= :mod-obj type)
                                      (contains? crossed id)
                                      (= (get sbo id) (get sto id))
                                      (not= :branch (attr-side (get resolutions id) :parent-id)))))
                          mod-del)
        restored (crossing-restores crossed resolutions)

        ;; same-parent reorders, on the tree as the target has it. A
        ;; reordered parent the exclusion names keeps the target's order
        reorder-changes (when (= :merge order-mode)
                          (page-reorder-changes to oo sbo sto
                                                (into {} (remove (fn [[id _]] (contains? drop-ids id))) reorders)
                                                resolutions page-id))

        ;; `:dropped` `:expand`/`:page-root`: the target's shapes the
        ;; deleted container would take with it move out before the delete
        expand-moves  (if (contains? #{:expand :page-root} dropped-mode)
                        (expand-relocations to deleted root-id dropped-mode)
                        {})
        expand-changes (move-changes expand-moves page-id)

        ;; additions: present in the source, absent from the base and the
        ;; target, plus the shapes a modify-delete conflict resolved to
        ;; `:branch` restores (the target's delete was recursive: the whole
        ;; surviving subtree comes back, except the descendants the target
        ;; still has — it moved them out before deleting)
        additions (into #{}
                        (filter (fn [id]
                                  (and (keep? id)
                                       (contains? oo id)
                                       (not (contains? bo id))
                                       (not (contains? to id)))))
                        (keys oo))
        added-set (if (contains? #{:conflict :cascade} lost-mode)
                    ;; under `:lost :conflict` the region conflict on the
                    ;; lost root decides an addition's fate; under
                    ;; `:cascade` the container goes with its whole subtree
                    (into #{} (remove lost) additions)
                    additions)
        ;; a modify-delete resolved to `:branch` re-adds its whole
        ;; surviving subtree (the target's delete was recursive), except
        ;; the descendants the target still has — it moved them out before
        ;; deleting. Under `:lost :conflict` the region conflict on the
        ;; lost root decides instead: resolved to `:branch`, the root's
        ;; whole subtree comes back.
        restore-set
        (into #{}
              (remove (fn [id] (or (contains? to id) (contains? drop-ids id))))
              (into #{}
                    (mapcat #(subtree-ids oo %))
                    (cond
                      (= :conflict lost-mode)
                      (into #{} (comp (filter (fn [[_ r]]
                                                (and (keep? r)
                                                     (= :branch (get resolutions r)))))
                                      (map second))
                            lost-pairs)

                      (= :cascade lost-mode)
                      []

                      :else
                      (keep (fn [id]
                              (when (and (keep? id)
                                         (contains? bo id)
                                         (not (contains? to id))
                                         (not (snil= (get sbo id) (get soo id)))
                                         (= :branch (get resolutions id)))
                                id))
                            (keys oo)))))
        all-adds (set/union added-set restore-set)

        ;; where each shape is created: its parent, its frame and the index
        ;; it takes there (see `placement` for orphans)
        placements (into {} (map (fn [id] [id (placement oo to all-adds lost-mode root-id id)])) all-adds)

        ;; topological order so a newly-added parent is created before its
        ;; newly-added children; within one parent, the source's sibling
        ;; order (`:index`), so added siblings keep it
        ordered
        (loop [pending (vec all-adds) done #{} out []]
          (if (empty? pending)
            out
            (let [ready (filterv (fn [id]
                                   (let [p (:parent (get placements id))]
                                     (or (root-id? p) (contains? to p) (contains? done p))))
                                 pending)
                  ready (if (seq ready) ready (subvec pending 0 1))]
              (recur (filterv (complement (set ready)) pending)
                     (into done ready)
                     (into out (sort-by (juxt :depth :index)
                                        (map (fn [id] (assoc (get placements id) :id id))
                                             ready)))))))

        add-changes
        (mapv (fn [{:keys [id parent frame index]}]
                (let [o (get oo id)]
                  {:type :add-obj
                   :page-id page-id
                   :id id
                   ;; container shapes (frame/group/…) require `:shapes`; reset
                   ;; it to empty so the schema is valid and children get
                   ;; appended by their own add-obj (add-shape inserts at index)
                   :obj (cond-> o (contains? o :shapes) (assoc :shapes []))
                   :parent-id parent
                   :frame-id frame
                   :index index
                   :ignore-touched true}))
              ordered)

        ;; reparenting of EXISTING shapes — applied last, after new
        ;; containers exist and attr/add changes settled. A move whose
        ;; shape the exclusion dropped cannot travel, and one into a
        ;; parent the result lacks lands as `landed-move` says. A shape a
        ;; crossing move sends back to a parent the result lacks takes
        ;; an orphan's slot under the nearest ancestor the result keeps
        ;; (`placement`): left where it is, it would still hold the
        ;; shape that crossing move carries into it
        move-changes (into []
                           (keep (fn [{:keys [shapes] :as ch}]
                                   (let [id (first shapes)]
                                     (when-not (contains? drop-ids id)
                                       (or (landed-move ch oo to all-adds lost lost-mode root-id)
                                           (when (contains? restored id)
                                             (let [{:keys [parent index]}
                                                   (placement oo to all-adds :reparent-to-ancestor root-id id)]
                                               (assoc ch :parent-id parent :index index))))))))
                           (page-move-changes to oo sbo sto resolutions crossed page-id))

        ;; `:del-obj` takes the container's whole subtree as the target
        ;; has it, so a shape a move takes out of a deleted container
        ;; would go with it: it leaves for the page root before the
        ;; deletes, and its own move then places it. `:expand` and
        ;; `:page-root` already lifted it with the relocations
        evacuate-changes
        (when-not (contains? #{:expand :page-root} dropped-mode)
          (let [gone    (into #{} (keep (fn [{:keys [type id]}] (when (= :del-obj type) id))) mod-del)
                inside? (fn [id]
                          (loop [cur (:parent-id (get to id)) n (count to)]
                            (cond
                              (root-id? cur)       false
                              (contains? gone cur) true
                              (neg? n)             false
                              :else                (recur (:parent-id (get to cur)) (dec n)))))]
            (into []
                  (comp (mapcat :shapes)
                        (filter inside?)
                        (map (fn [id]
                               {:type :mov-objects :page-id page-id :parent-id root-id
                                :shapes [id] :ignore-touched true})))
                  move-changes)))

        ;; `:refuse`: the merge cannot place these shapes where they
        ;; belong, so it refuses instead, naming the container
        refused
        (concat
         (when (= :refuse lost-mode)
           (->> (set/union added-set restore-set)
                (keep (fn [id] (when-let [r (get lost id)] [r id])))
                (group-by first)
                (map (fn [[r pairs]]
                       {:kind :shape-orphan :status :unsupported :id r
                        :page-id page-id
                        :label (entity-label :shape (get bo r))
                        :policy :addition-under-deleted-parent
                        :shapes (mapv second pairs)}))))
         (when (= :refuse dropped-mode)
           (map (fn [f]
                  {:kind :shape-orphan :status :unsupported :id f
                   :page-id page-id
                   :label (entity-label :shape (get to f))
                   :policy :addition-under-deleted-parent
                   :shapes (into [] (remove #(contains? bo %)) (rest (preorder-ids to f)))})
                dropped-roots)))

        changes (into (vec (concat reorder-changes expand-changes evacuate-changes mod-del))
                      (concat add-changes move-changes))
        {:keys [groups layouts]} (stale-containers bo to oo sbo sto soo own-drop changes)

        ;; the texts a per-attr resolution writes with the content of
        ;; one side and the geometry of the other: the cases `mod-del`
        ;; resolves per attr (`shape-resolved-ops`)
        stale-texts
        (->> (set/intersection (set (keys sto)) (set (keys soo)))
             (filter (fn [id]
                       (let [res (get shape-res id)
                             b   (get sbo id)
                             t   (get sto id)
                             o   (get soo id)]
                         (and (map? res) (keep? id)
                              (not= t b) (not= o b) (not= o t)
                              (stale-text? t o (get to id) (get oo id) res)))))
             (sort)
             (vec))]
    {:changes       (cond-> changes
                      (seq groups) (conj {:type :reg-objects :page-id page-id :shapes groups}))
     :unsupported   (into #{} refused)
     :stale-layouts layouts
     :stale-texts   stale-texts}))

(defn- page-resolutions
  "Function from a page id to the resolutions the page-local flat passes
  (guides, flows, default grids, plugin data) read, keyed by their id on
  the page. A resolution keyed `[page-id id]` answers for `id` on that
  page alone, as those entries of the summary are keyed (`page-scoped`).
  A bare `id` key, the form before those ids carried their page, still
  answers for `id` on every page, and a page's own resolution wins over
  it. `page-ids` tells a scoped key from a bare `[namespace key]` plugin
  id. The shape pass reads the bare ids only, as the summary keys shape
  conflicts."
  [resolutions page-ids]
  (let [by-page (reduce-kv (fn [acc k v]
                             (if (and (vector? k) (= 2 (count k)) (contains? page-ids (first k)))
                               (assoc-in acc k v)
                               acc))
                           {}
                           resolutions)]
    (fn [page-id]
      (if-let [own (get by-page page-id)]
        (merge resolutions own)
        resolutions))))

(defn compute-changes
  "Translate the merge of `branch` into `source` into a vector of raw
  change maps applicable to `source` via
  `app.common.files.changes/process-changes`. An update from the source
  passes the two the other way round: the branch as `source`, the
  source file as `branch`, with the resolutions inverted.

  Clean changes are always included. Conflicting entities are included
  only for those `resolutions` selects `:branch` (the caller must ensure
  no conflict remains unresolved before applying).

  Returns `{:changes [..] :unsupported #{kinds..} :stale-layouts {page-id
  [ids..]} :stale-texts {page-id [ids..]}}`. When `:unsupported` is
  non-empty the caller must refuse the merge: `:page-attrs` (the
  residual page attrs no pass handles) is untranslatable, the shape pass
  reports its `:refuse` policy refusals there too, and so does
  `compute-merge` for a cycle the merge would close. `:stale-layouts`
  names, per page, the flex and grid layouts whose children both sides
  changed: the merge cannot lay them out, so their child positions
  describe one side until an editor reflows them (see
  `page-shape-changes`). `:stale-texts` names, per page, the texts a
  per-attr resolution gives the content of one side and a geometry of
  the other that differs by more than a move: the merge cannot measure
  text, so their `:position-data`, and an auto-sized text's size,
  describe the content side's box until an editor measures them again
  (see `stale-text?`).

  The 5-arity accepts the `compute-merge` summary the caller usually
  already computed (for the conflict gate), so the full three-way diff is
  not run a second time just to derive `:unsupported`. The 6-arity takes
  the EXCLUSION SET on top: a set of `change-key` strings naming the
  entities the compare panel's user deselected.

  An excluded entity is treated as resolved to the TARGET side: no change
  is emitted for it and the target keeps its own value. That is the
  recorded choice, not a silent win for one side: the user deselected
  the change, so the
  result is exactly what the target has, and a conflicting entity lands
  there whatever `resolutions` says. Excluding an added shape cascades to
  every shape `branch` places under it (its added descendants and any
  shape it reparented there), so no emitted change can reference a parent
  the merge does not create; the alternative policy, refusing the
  exclusion and naming those shapes instead, stays documented and is not
  the working default.

  A component copy takes, per attr, the side the copy rule picks
  (`copy-conflict-sides`) whatever `resolutions` says, which only
  decides the attrs the rule leaves open. A copy's `:applied-tokens` is
  written as one map merged token attr by token attr: the rule's side
  for the settled ones, the user's side for the open ones
  (`copy-resolution`). The operations written on a copy never mark an
  override `branch` does not have (`copy-touched-ops`). The attrs the
  rule leaves at the target's value follow the component through
  `sync-copies`, which the caller runs after applying these changes."
  ([base source branch]
   (compute-changes base source branch {}))
  ([base source branch resolutions]
   (compute-changes base source branch resolutions nil))
  ([base source branch resolutions merge-summary]
   (compute-changes base source branch resolutions merge-summary nil))
  ([base source branch resolutions merge-summary excluded]
   (let [merge-summary (or merge-summary (compute-merge base source branch :branch->source))
         resolutions   (or resolutions {})
         page-res      (page-resolutions resolutions
                                         (into #{} (mapcat (comp keys :pages-index)) [base source branch]))
         ;; a `:settled` entry applies nothing, so excluding it excludes
         ;; nothing: its key names a copy the rule decides whatever the
         ;; selection says
         excluded      (into #{}
                             (remove (into #{}
                                           (comp (filter settled?) (map change-key))
                                           (:changes merge-summary)))
                             excluded)
         ;; a kind no pass can translate refuses the merge UNLESS the user
         ;; excluded the entry carrying it: an excluded change is dropped
         ;; on the user's word, never silently
         unsupported   (->> (concat (:changes merge-summary) (:conflicts merge-summary))
                            (remove settled?)
                            (remove #(contains? excluded (change-key %)))
                            (unsupported-kinds))

         excl?   (fn [kind ctx id]
                   (contains? excluded (change-key (assoc ctx :kind kind :id id))))
         drop-ex (fn [kind ctx coll]
                   (if (empty? excluded)
                     coll
                     (into {} (remove (fn [[id _]] (excl? kind ctx id))) coll)))
         ;; an excluded entity is dropped from the three collections of
         ;; every flat pass, so the pass sees it as absent on all three
         ;; sides and emits nothing for it: a clean change is skipped and
         ;; a conflicting entity lands on the target's value
         flat    (fn [kind ctx b t o add-fn mod-fn del-fn]
                   (flat-changes (drop-ex kind ctx b) (drop-ex kind ctx t) (drop-ex kind ctx o)
                                 (if-let [pid (:page-id ctx)] (page-res pid) resolutions)
                                 add-fn mod-fn del-fn))

         ;; colors/typographies classified without :modified-at (the apply
         ;; regenerates it via `touch`, so the emitted values may omit it)
         colors (flat :color {}
                      (strip-modified-at (:colors base))
                      (strip-modified-at (:colors source))
                      (strip-modified-at (:colors branch))
                      (fn [_ o] {:type :add-color :color o})
                      (fn [_ o] {:type :mod-color :color o})
                      (fn [id] {:type :del-color :id id}))

         typos  (flat :typography {}
                      (strip-modified-at (:typographies base))
                      (strip-modified-at (:typographies source))
                      (strip-modified-at (:typographies branch))
                      (fn [_ o] {:type :add-typography :typography o})
                      (fn [_ o] {:type :mod-typography :typography o})
                      (fn [id] {:type :del-typography :id id}))

         media  (flat :media {}
                      (:media base) (:media source) (:media branch)
                      (fn [_ o] {:type :add-media :object o})
                      (fn [_ o] {:type :mod-media :object o})
                      (fn [id] {:type :del-media :id id}))

         ;; file-level plugin-data (flattened to [ns key] -> value)
         file-plugins (flat :file-plugin {}
                            (flatten-plugin-data (:plugin-data base))
                            (flatten-plugin-data (:plugin-data source))
                            (flatten-plugin-data (:plugin-data branch))
                            (fn [[ns k] v] {:type :set-plugin-data :object-type :file :namespace ns :key k :value v})
                            (fn [[ns k] v] {:type :set-plugin-data :object-type :file :namespace ns :key k :value v})
                            (fn [[ns k]] {:type :set-plugin-data :object-type :file :namespace ns :key k :value nil}))

         ;; file options: every side carries every option (`file-options`
         ;; fills the default), so no option is ever added or deleted
         file-opts (flat :file-option {}
                         (file-options base) (file-options source) (file-options branch)
                         set-option-change set-option-change (fn [_] nil))

         ;; tokens source: always present on every side (nil = self), so
         ;; never added or deleted. The change names the target document.
         ids       (self-ids base source branch)
         set-source (fn [_ library-id]
                      {:type :set-tokens-source :file-id (:id source) :library-id library-id})
         source-changes (flat :tokens-source {}
                              (tokens-source base ids) (tokens-source source ids)
                              (tokens-source branch ids)
                              set-source set-source (fn [_] nil))

         ;; pages: add (full page incl. objects) / delete + rename (mod-page)
         bpi (:pages-index base) mpi (:pages-index source) opi (:pages-index branch)
         bpids (set (keys bpi)) mpids (set (keys mpi)) opids (set (keys opi))
         common-pages (set/intersection mpids opids)
         tri-common-pages (set/intersection bpids mpids opids)

         ;; presence over page CONTENT (mirrors `diff-pages`): a clean delete
         ;; requires the source untouched; a delete conflict resolved to `:branch`
         ;; either deletes (branch deleted) or RESTORES the full branch page
         ;; via the add-fn (source deleted, branch edited)
         page-presence (->> (flat :page {}
                                  (page-content-map bpi bpids)
                                  (page-content-map mpi mpids)
                                  (page-content-map opi opids)
                                  (fn [pid _] {:type :add-page :page (get opi pid)})
                                  (fn [_ _] nil)
                                  (fn [pid] {:type :del-page :id pid}))
                            (filterv some?))
         pmeta (fn [pi] (into {} (map (fn [id] [id (page-meta (get pi id))])) tri-common-pages))
         bpm (pmeta bpi) tpm (pmeta mpi) opm (pmeta opi)
         page-meta-changes (->> (flat :page {} bpm tpm opm
                                      (fn [_ _] nil)
                                      (fn [pid m] (-> (page-meta-clears (get tpm pid) m)
                                                      (assoc :type :mod-page :id pid)))
                                      (fn [_] nil))
                                (filterv some?))

         ;; page guides / flows per common page
         page-guides (into []
                           (mapcat (fn [pid]
                                     (flat :page-guide {:page-id pid}
                                           (get-in base [:pages-index pid :guides] {})
                                           (get-in source [:pages-index pid :guides] {})
                                           (get-in branch [:pages-index pid :guides] {})
                                           (fn [gid g] {:type :set-guide :page-id pid :id gid :params g})
                                           (fn [gid g] {:type :set-guide :page-id pid :id gid :params g})
                                           (fn [gid] {:type :set-guide :page-id pid :id gid :params nil}))))
                           common-pages)
         page-flows (into []
                          (mapcat (fn [pid]
                                    (flat :page-flow {:page-id pid}
                                          (get-in base [:pages-index pid :flows] {})
                                          (get-in source [:pages-index pid :flows] {})
                                          (get-in branch [:pages-index pid :flows] {})
                                          (fn [fid f] {:type :set-flow :page-id pid :id fid :params f})
                                          (fn [fid f] {:type :set-flow :page-id pid :id fid :params f})
                                          (fn [fid] {:type :set-flow :page-id pid :id fid :params nil}))))
                          common-pages)

         ;; page default-grids per common page
         page-grids (into []
                          (mapcat (fn [pid]
                                    (flat :page-grid {:page-id pid}
                                          (get-in base [:pages-index pid :default-grids] {})
                                          (get-in source [:pages-index pid :default-grids] {})
                                          (get-in branch [:pages-index pid :default-grids] {})
                                          (fn [gt p] {:type :set-default-grid :page-id pid :grid-type gt :params p})
                                          (fn [gt p] {:type :set-default-grid :page-id pid :grid-type gt :params p})
                                          (fn [gt] {:type :set-default-grid :page-id pid :grid-type gt :params nil}))))
                          common-pages)

         ;; page-level plugin-data per common page (flattened to [ns key] -> value)
         page-plugins (into []
                            (mapcat (fn [pid]
                                      (flat :page-plugin {:page-id pid}
                                            (flatten-plugin-data (get-in base [:pages-index pid :plugin-data] {}))
                                            (flatten-plugin-data (get-in source [:pages-index pid :plugin-data] {}))
                                            (flatten-plugin-data (get-in branch [:pages-index pid :plugin-data] {}))
                                            (fn [[ns k] v] {:type :set-plugin-data :object-type :page :object-id pid :namespace ns :key k :value v})
                                            (fn [[ns k] v] {:type :set-plugin-data :object-type :page :object-id pid :namespace ns :key k :value v})
                                            (fn [[ns k]] {:type :set-plugin-data :object-type :page :object-id pid :namespace ns :key k :value nil}))))
                            common-pages)

         ;; page order: reorder the common pages to branch's order via
         ;; mov-page. Every :index counts the FULL :pages vector as it is
         ;; when the op runs: the presence changes above are already in it
         ;; and the moves before it have landed, so a page the source added keeps
         ;; its slot while the common pages reorder around it.
         page-order-changes
         (let [order-of (fn [data] (filterv tri-common-pages (or (:pages data) [])))
               bo (order-of base) mo (order-of source) oo (order-of branch)]
           (if (and (not (excl? :page-order {} :page-order))
                    (not= oo bo)
                    (or (= mo bo) (= (get resolutions :page-order) :branch)))
             (let [run-pages (reduce (fn [pages change]
                                       (case (:type change)
                                         :add-page (:pages (ctpl/add-page {:pages pages} (:page change)))
                                         :del-page (:pages (ctpl/delete-page {:pages pages} (:id change)))
                                         pages))
                                     (vec (or (:pages source) []))
                                     page-presence)
                   ;; target: the common pages in branch's order, every
                   ;; other page where it already is
                   target (first (reduce (fn [[out order] pid]
                                           (if (and (contains? tri-common-pages pid) (seq order))
                                             [(conj out (first order)) (rest order)]
                                             [(conj out pid) order]))
                                         [[] oo]
                                         run-pages))]
               ;; land the pages left to right: slot i is already the right
               ;; index against the vector the op runs on (the prefix before
               ;; i is settled and the page comes from below it)
               (loop [cur run-pages i 0 out []]
                 (cond
                   (>= i (count target))
                   out

                   (= (nth cur i) (nth target i))
                   (recur cur (inc i) out)

                   :else
                   (let [pid (nth target i)]
                     (recur (d/insert-at-index cur i [pid])
                            (inc i)
                            (conj out {:type :mov-page :id pid :index i}))))))
             []))

         ;; shapes: the tree-shape policies act per page (see
         ;; `page-shape-changes`); its `:unsupported` entries name the
         ;; container a `:refuse` alternative could not place under
         dir        (or (:dir merge-summary) :branch->source)
         shapes-res (mapv (fn [pid] (page-shape-changes base source branch resolutions pid dir excluded))
                          common-pages)
         shapes     (into [] (mapcat :changes) shapes-res)

         ;; components: row metadata (shapes handled by the shape/page
         ;; passes), one or more changes per row (`component-changes`)
         components (into []
                          cat
                          (flat :component {}
                                (strip-modified-at (:components base))
                                (strip-modified-at (:components source))
                                (strip-modified-at (:components branch))
                                (fn [_ c] (component-changes nil c))
                                (fn [id c] (component-changes (get-in source [:components id]) c))
                                (fn [id] [{:type :del-component :id id}])))

         bl (:tokens-lib base) ml (:tokens-lib source) ol (:tokens-lib branch)
         set-ids (set/union (lib-set-ids bl) (lib-set-ids ml) (lib-set-ids ol))

         ;; set add/delete, presence over set CONTENT (mirrors `diff-tokens`):
         ;; a new set carries metadata only (tokens come from the per-token
         ;; pass); a RESTORED set (delete conflict resolved to `:branch`)
         ;; carries its tokens, since the per-token pass skips deleted sets
         set-presence (->> (flat :token-set {}
                                 (set-content-map bl)
                                 (set-content-map ml)
                                 (set-content-map ol)
                                 (fn [sid _] {:type :set-token-set :id sid :attrs (set-restore-attrs ol bl sid)})
                                 (fn [_ _] nil)
                                 (fn [sid] {:type :set-token-set :id sid :attrs nil}))
                           (filterv some?))

         ;; set rename: take branch name/description, keep the source's tokens
         ;; (the per-token pass then layers branch's token edits). Emitted
         ;; before token-vals. An excluded rename leaves the target's name
         ;; standing, so the set-order moves below address that name.
         common-sets (set/intersection (lib-set-ids bl) (lib-set-ids ml) (lib-set-ids ol))
         rename-wins? (fn [sid]
                        (and (not (excl? :token-set-rename {} sid))
                             (set-rename-wins? bl ml ol resolutions sid)))
         set-rename-changes
         (into []
               (comp (filter rename-wins?)
                     (map (fn [sid] {:type :set-token-set :id sid :attrs (set-rename-attrs ml ol sid)})))
               common-sets)

         ;; activation: each half settles the way `diff-tokens` classified
         ;; it, and one :set-tokens-status carries both, because the change
         ;; replaces the whole status. An excluded half settles to the
         ;; target's value, so the change leaves it as it is.
         settle (fn [b m o kind k]
                  (cond
                    (excl? kind {} k) m
                    (= o b) m
                    (= m b) o
                    (= o m) m
                    (= (get resolutions k) :branch) o
                    :else m))
         source-theme-ids (active-theme-ids source)
         source-set-ids   (active-set-ids source)
         theme-ids        (settle (active-theme-ids base) source-theme-ids (active-theme-ids branch)
                                  :token-active-themes :active-themes)
         active-ids       (settle (active-set-ids base) source-set-ids (active-set-ids branch)
                                  :token-active-sets :active-sets)
         active-changes
         (if (and (= theme-ids source-theme-ids) (= active-ids source-set-ids))
           []
           [{:type :set-tokens-status :theme-ids theme-ids :set-ids active-ids}])

         ;; set order: reorder the source's common sets to branch's order using
         ;; "move nᵢ before nᵢ₊₁" right-to-left. Emitted after renames so set
         ;; names are settled.
         set-order-changes
         (let [bo (set-order-by-id bl common-sets)
               mo (set-order-by-id ml common-sets)
               oo (set-order-by-id ol common-sets)]
           (if (and (not (excl? :token-set-order {} :token-set-order))
                    (not= oo bo)
                    (or (= mo bo) (= (get resolutions :token-set-order) :branch)))
             ;; the moves address the sets by name as the renames above
             ;; leave them: branch's name where the rename wins, the source's
             ;; where the source's rename stands
             (let [names (mapv (fn [sid]
                                 (ctob/get-name
                                  (ctob/get-set (if (rename-wins? sid) ol ml) sid)))
                               oo)]
               (vec (for [i (range (- (count names) 2) -1 -1)]
                      {:type :move-token-set
                       :from-path (set-name->path (nth names i))
                       :to-path (set-name->path (nth names i))
                       :before-path (set-name->path (nth names (inc i)))
                       :before-group false})))
             []))
         ;; sets deleted on either side (relative to the base) are decided
         ;; wholesale at set level (delete, or restore-with-tokens); skip
         ;; their per-token pass (mirrors `diff-tokens`)
         skip-set-ids (into #{} (filter (fn [sid]
                                          (and (contains? (lib-set-ids bl) sid)
                                               (or (not (contains? (lib-set-ids ml) sid))
                                                   (not (contains? (lib-set-ids ol) sid))))))
                            set-ids)
         ;; a set whose creation the exclusion drops cannot take tokens:
         ;; its per-token pass goes with it (the dependents rule shapes
         ;; get in `page-shape-changes`), or the tokens would address a set
         ;; the merge never creates
         dropped-sets (into #{}
                            (filter (fn [sid]
                                      (and (not (contains? (lib-set-ids ml) sid))
                                           (excl? :token-set {} sid))))
                            set-ids)

         token-vals (into []
                          (comp (remove skip-set-ids)
                                (remove dropped-sets)
                                (mapcat (fn [sid]
                                          (flat :token {:set-id sid}
                                                (lib-tokens-by-id bl sid)
                                                (lib-tokens-by-id ml sid)
                                                (lib-tokens-by-id ol sid)
                                                (fn [tid t] {:type :set-token :set-id sid :token-id tid :attrs t})
                                                (fn [tid t] {:type :set-token :set-id sid :token-id tid :attrs t})
                                                (fn [tid] {:type :set-token :set-id sid :token-id tid :attrs nil})))))
                          set-ids)

         themes (flat :token-theme {}
                      (lib-themes bl) (lib-themes ml) (lib-themes ol)
                      (fn [tid t] {:type :set-token-theme :id tid :attrs t})
                      (fn [tid t] {:type :set-token-theme :id tid :attrs t})
                      (fn [tid] {:type :set-token-theme :id tid :attrs nil}))]

     {:unsupported (into unsupported (map :kind) (mapcat :unsupported shapes-res))
      ;; components before shapes so del-component can store the main-instance
      ;; objects (still on the page) before del-obj removes them
      :changes     (vec (concat page-presence components shapes page-meta-changes
                                page-guides page-flows page-grids page-plugins page-order-changes
                                colors typos media file-plugins (filterv some? file-opts)
                                (filterv some? source-changes)
                                set-presence set-rename-changes set-order-changes
                                token-vals themes
                                active-changes))
      :stale-layouts (into {}
                           (keep (fn [[pid {:keys [stale-layouts]}]]
                                   (when (seq stale-layouts) [pid stale-layouts])))
                           (map vector common-pages shapes-res))
      :stale-texts   (into {}
                           (keep (fn [[pid {:keys [stale-texts]}]]
                                   (when (seq stale-texts) [pid stale-texts])))
                           (map vector common-pages shapes-res))})))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; COPIES FOLLOW THE INTEGRATED COMPONENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn changed-components
  "Ids of the local components whose main instance `changes` modify,
  read against `data`, the document before they apply: the detection the
  workspace runs on every commit to sync copies
  (`app.common.files.changes/components-changed`). A deleted component
  has no copies left to follow it and is left out."
  [data changes]
  (into #{}
        (comp (mapcat #(cfc/components-changed data %))
              (filter #(some? (ctkl/get-component data %))))
        changes))

(defn sync-copies
  "Sync the copies of the local components `component-ids` in the
  document `data` of the file `file-id`, with Penpot's component sync
  (`app.common.logic.libraries/generate-sync-file-changes`): every attr a
  copy does not override takes its component's value. A sync that writes
  inside the main of another local component (a nested copy) makes that
  component sync in turn, as the workspace does, until no sync changes
  anything.

  Returns `{:data <synced data> :changes [<applied changes>]}`. The
  merge and the update run it after integrating, so the copies the
  comparison left with the target's value, or never saw (one added on
  the other side), match the integrated components."
  [file-id data component-ids]
  (let [limit (inc (count (:components data)))]
    (loop [pending (set component-ids)
           data    data
           out     []
           round   0]
      (if (or (empty? pending) (> round limit))
        {:data data :changes out}
        (let [[data out queued]
              (reduce (fn [[data out queued] component-id]
                        (let [libraries {file-id {:id file-id :data data}}
                              redo      (-> (pcb/empty-changes)
                                            (cll/generate-sync-file-changes nil :components file-id
                                                                            component-id file-id
                                                                            libraries file-id)
                                            :redo-changes)]
                          (if (empty? redo)
                            [data out queued]
                            [(cfc/process-changes data redo)
                             (into out redo)
                             (into queued (changed-components data redo))])))
                      [data out #{}]
                      pending)]
          (recur queued data out (inc round)))))))
