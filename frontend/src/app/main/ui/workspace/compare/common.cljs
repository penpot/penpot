;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.ui.workspace.compare.common
  "What every panel of the compare mode reads and does: the comparison
  as the store has it, and the actions the list, the navigator, the
  and the banner share."
  (:require
   [app.common.data :as d]
   [app.common.files.branch-merge :as bm]
   [app.common.files.helpers :as cfh]
   [app.common.geom.shapes :as gsh]
   [app.common.json :as json]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.data.workspace.branches :as dwb]
   [app.main.data.workspace.compare :as dwcp]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.foundations.assets.icon :as i]
   [app.main.ui.workspace.sidebar.branch-compare.common :as brc]
   [app.main.ui.workspace.sidebar.branch-compare.sides :as brs]
   [app.util.dom :as dom]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.webapi :as wapi]
   [cuerdas.core :as str]
   [rumext.v2 :as mf]))

(defn writable?
  "Whether the user can act on `branch` from the compare mode: update it,
  resolve its conflicts or integrate it. Only someone who can edit, on a
  branch that is open: an archived or merged branch is read-only."
  [branch can-edit]
  (boolean (and can-edit (= "open" (:status branch)))))

(defn open-review
  "The open review of `branch`: the one the user is inside (`info`,
  the review mode's row) when it is the branch's, else the first open
  one of `rows`, the reviews of the file. Nil without one."
  [branch info rows]
  (let [of-branch? #(and (= "open" (:status %))
                         (= (:id branch) (:file-branch-id %)))]
    (if (and (some? info) (of-branch? info))
      info
      (d/seek of-branch? rows))))

(defn use-comparison
  "The comparison of the compare mode, put together from the store:

    `:mode`        the `:workspace-compare` entry, and from it `:branch`,
                   `:phase`, `:selected` and `:hovered`;
    `:status`      of the diff (`:loading`, `:loaded`, `:error`);
    `:incoming`    true when the changes listed are main's;
    `:excluded`, `:viewed`, `:resolutions`  the marks on the diff, and
                   `:by-hand` what was picked one by one on conflicts;
    `:diff`, `:data`, `:copies`  what the detail and the export read;
    `:model`       the list of changes (`brc/change-model`);
    `:conflicts`   the list of conflicts (`brc/conflict-model`);
    `:rows`        the rows of the phase, in the order of its list;
    `:item`        the change or conflict chosen, and `:res` its
                   resolution when it is a conflict;
    `:writable`    whether the user can act on the branch (`writable?`).
                   The team permission is read, not `refs/permissions`,
                   which takes edition away while comparing;
    `:reviews`     whether branch reviews are on, and `:review` the open
                   review of the branch, nil without one."
  []
  (let [mode      (mf/deref refs/compare-mode)
        diff-st   (mf/deref refs/branch-diff)
        attempt   (mf/deref refs/branch-conflicts)
        data      (mf/deref refs/workspace-data)
        team      (mf/deref refs/team)
        context   (mf/deref refs/branch-context)
        reviews?  (dwbr/enabled?)
        reviews   (mf/deref refs/branch-reviews)
        preview   (mf/deref refs/branch-review-preview)

        {:keys [branch phase selected]} mode
        {:keys [status diff resolutions by-hand]} diff-st
        incoming? (= :source->branch (:direction diff-st))
        excluded  (dwb/diff-excluded diff-st)
        viewed    (or (:viewed diff-st) #{})
        active    (:filter mode)
        since     (:since mode)
        profile   (mf/deref refs/profile)

        model     (mf/with-memo [diff active excluded viewed data since]
                    (brc/change-model diff {:filter active
                                            :excluded excluded
                                            :viewed viewed
                                            :since (into #{} (keys since))
                                            :pages-index (:pages-index data)
                                            :pages (:pages data)}))
        conflicts (mf/with-memo [attempt diff-st branch resolutions]
                    (brc/conflict-model (dwcp/get-conflicts attempt diff-st (:id branch))
                                        (or resolutions {})))
        rows      (if (= phase :resolve) (:rows conflicts) (:rows model))
        item      (mf/with-memo [rows selected]
                    (some #(when (= selected (dwcp/item-key %)) %) rows))
        ;; the branch context follows the status of the open branch; the
        ;; row the compare mode was entered with may be older
        branch-status (if (= (:id branch) (:id context)) (:status context) (:status branch))]
    {:mode        mode
     :branch      branch
     :phase       phase
     :selected    selected
     :hovered     (:hovered mode)
     :hovered-from (:hovered-from mode)
     :status      status
     :incoming    incoming?
     :excluded    excluded
     :viewed    viewed
     :resolutions (or resolutions {})
     :by-hand     (or by-hand {})
     :diff        diff
     :data        data
     :copies      (:copies diff)
     :model       model
     :conflicts   conflicts
     :rows        rows
     :item        item
     :res         (get resolutions (:id item))
     :since       since
     :profile-id  (:id profile)
     :writable    (writable? {:status branch-status}
                             (get-in team [:permissions :can-edit]))
     :reviews     reviews?
     :review      (when reviews?
                    (open-review branch (:info preview) (:data reviews)))}))

;; --- What the canvas shows

(defn main-objects
  "The layers of page `page-id` as main has them, from `objects`, the
  page as the open branch has it. `items` are the entries of the diff
  listed, main's own when `incoming`, and `other` the changes of its
  other direction (`:other-changes` of the mode): main lacks what the
  branch changed and has what main itself changed."
  [objects page-id items other incoming]
  (let [on-page (fn [items] (filterv #(= page-id (:page-id %)) items))
        [own others] (if incoming [:source :branch] [:branch :source])]
    (-> objects
        (brs/side-objects (on-page items) :source :branch own)
        (brs/side-objects (on-page other) :source :branch others))))

(defn main-extent
  "The rect that holds every layer of `main` (`main-objects`), nil for an
  empty page."
  [main]
  (let [shapes (cfh/get-immediate-children main)]
    (when (seq shapes)
      (gsh/shapes->rect shapes))))

(defn- get-center
  [objects id]
  (when-let [{:keys [x y width height]} (get-in objects [id :selrect])]
    {:x (+ x (/ width 2)) :y (+ y (/ height 2))}))

(defn align-offset
  "How far main is moved, as `{:x :y}` in page units, so the layer of
  entry `item` sits in main's half where the canvas has it in its own:
  the centre of the layer in `canvas` (the page as the canvas shows it)
  less its centre in `main`. Nil when there is nothing to line up: no
  entry, an entry that is no layer, a layer one side lacks, or the same
  place on both."
  [canvas main item]
  (when (= :shape (:kind item))
    (let [to   (get-center canvas (:id item))
          from (get-center main (:id item))]
      (when (and (some? to) (some? from) (not= to from))
        {:x (- (:x to) (:x from))
         :y (- (:y to) (:y from))}))))

(defn align-none-reason
  "Why main is not moved for the entry `item` (`align-offset` is nil):
  `:same-place` when both sides have its layer in one place, `:one-side`
  when only one has it, and `:no-layer` when there is no layer to line up
  with."
  [canvas main item]
  (if (= :shape (:kind item))
    (if (and (contains? canvas (:id item)) (contains? main (:id item)))
      :same-place
      :one-side)
    :no-layer))

(defn can-peek?
  "Whether holding M shows main on the canvas: only while comparing a
  branch to main, with the changes shown, where the canvas shows the
  branch as it is (`canvas-objects`)."
  [{:keys [mode phase incoming]}]
  (and (not= phase :resolve)
       (not incoming)
       (not (:hidden mode))))

(defn canvas-objects
  "The layers of the page `page-id` as the canvas shows them in the
  compare mode, from `objects`, the page as the open branch has it. The
  canvas shows what the action on offer leaves:

    - listing main's changes, the branch with the ones kept brought in;
    - resolving, the choices made so far on top of that;
    - while peeking (`:peek`), main in place of the branch.

  Returns `{:kind :objects}` with `:kind` one of `:update`, `:result` or
  `:main`, or nil when the canvas shows the branch as it is."
  [{:keys [mode phase incoming model conflicts resolutions excluded]} objects page-id]
  (let [on-page?  #(= page-id (:page-id %))
        incoming* (fn [objects]
                    (brs/side-objects objects
                                      (filterv #(and (on-page? %)
                                                     (brc/selectable-item? %)
                                                     (not (contains? excluded (:key %))))
                                               (:items model))
                                      :source :branch :source))
        result
        (cond
          (:hidden mode)
          nil

          (= phase :resolve)
          {:kind :result
           :objects (brs/resolved-objects (cond-> objects incoming incoming*)
                                          (filterv on-page? (:conflicts conflicts))
                                          resolutions)}

          incoming
          {:kind :update :objects (incoming* objects)}

          (:peek mode)
          {:kind :main
           :objects (main-objects objects page-id (:items model) (:other-changes mode) false)})]
    (when (and (some? result) (not (identical? objects (:objects result))))
      result)))

(defn peeked-objects
  "The layers of the page `page-id` as main has them while M is held (see
  `canvas-objects`), from the mode, the state of its diff and `objects`,
  the page as the open branch has it. Nil the rest of the time. It is for
  what is drawn over the canvas and names its layers: a board main lacks
  must take its name with it."
  [mode {:keys [diff direction]} objects page-id]
  (when (and (:peek mode)
             (can-peek? {:mode mode
                         :phase (:phase mode)
                         :incoming (= :source->branch direction)}))
    (main-objects objects
                  page-id
                  (concat (:changes diff) (:conflicts diff))
                  (:other-changes mode)
                  false)))

(defn titled-objects
  "The layers of the page whose names the canvas writes over its boards,
  from `objects`, while comparing (`mode`, with the state of its diff,
  `diff-st`): the board chosen goes without its name, as the tag of its
  mark says it in that place (`app.main.ui.workspace.compare.overlays`)."
  [mode {:keys [diff]} objects]
  (let [selected (:selected mode)
        item     (when (and (some? selected) (not (:hidden mode)) (not (:peek mode)))
                   (d/seek #(= selected (dwcp/item-key %))
                           (concat (:changes diff) (:conflicts diff))))]
    (if (and (some? item) (contains? objects (:id item)) (brc/top-board? objects item))
      (assoc-in objects [(:id item) :name] "")
      objects)))

(defn chosen-marks
  "The marks of `marks` the canvas shows with the entry `selected`
  chosen: its own, the ones of the layers that use it (`:usage`) and the
  one of the entry whose row is under the pointer (`hovered`), so the
  canvas is not crowded. All of them with none chosen."
  [selected hovered marks]
  (if (some? selected)
    (filterv #(or (= selected (:key %))
                  (= hovered (:key %))
                  (= :usage (:status %)))
             marks)
    marks))

(defn layer-entry
  "The key of the entry of `rows` that answers for the layers `ids` (the
  ones under the pointer) of `objects`: the entry of one of them or of
  the closest layer that holds it, as a change of a board is the change
  of what is in it. With several, the one of the deepest layer."
  [rows objects ids]
  (let [by-layer (into {}
                       (comp (filter #(= :shape (:kind %)))
                             (map (juxt :id dwcp/item-key)))
                       rows)
        ;; up to the root of the page, which is its own parent
        chain    (fn [id]
                   (loop [id id found []]
                     (let [parent-id (:parent-id (get objects id))]
                       (if (or (nil? id) (some #(= id %) found))
                         found
                         (recur (when (not= parent-id id) parent-id)
                                (conj found id))))))
        depth    (fn [id] (count (chain id)))
        holder   (fn [id] (some #(when (contains? by-layer %) %) (chain id)))]
    (when (seq by-layer)
      (some->> (keep holder ids)
               (seq)
               (apply max-key depth)
               (get by-layer)))))

;; --- Moving through the list

(defn row-position
  "The place of the row `item-key` in `rows`, from zero; nil when no row
  has it."
  [rows item-key]
  (first (keep-indexed (fn [idx row]
                         (when (= item-key (dwcp/item-key row)) idx))
                       rows)))

(defn select-step
  "Choose the row `offset` rows away from the one chosen."
  [{:keys [rows selected]} offset]
  (when-let [item-key (brc/step rows selected offset)]
    (st/emit! (dwcp/select item-key))))

(defn next-unviewed
  "The key of the change that marking the one chosen as viewed goes to:
  the next one, going round, that is neither viewed nor settled by the
  copy rule. Nil when there is none."
  [{:keys [rows selected viewed]}]
  (brc/next-pending rows selected
                    #(or (bm/settled? %)
                         (contains? viewed (dwcp/item-key %)))))

(defn verdict
  "The main action on the entry `item` chosen while comparing:
  `:resolve` for a conflict, which waits for a choice and is never only
  viewed, `:viewed` for any other change."
  [item]
  (if (brc/conflict? item) :resolve :viewed))

(defn viewed?
  "Whether the change chosen is marked as viewed."
  [{:keys [selected viewed]}]
  (contains? viewed selected))

(defn viewed-target
  "What the viewed key does to the change chosen. One not viewed yet
  gets the mark, `:mark` true, and `:key` names the next change not
  viewed to go to, nil when there is none. One viewed loses the mark,
  `:mark` false, and stays chosen."
  [comparison]
  (if (viewed? comparison)
    {:mark false}
    {:mark true :key (next-unviewed comparison)}))

(defn toggle-viewed
  "Mark the change chosen as viewed and go to the next one not viewed
  yet, or, when it is viewed already, clear the mark and stay on it."
  [{:keys [selected item] :as comparison}]
  (let [{:keys [mark] :as target} (viewed-target comparison)]
    (when (some? item)
      (st/emit! (dwb/toggle-diff-viewed selected mark)))
    (when-let [item-key (:key target)]
      (st/emit! (dwcp/select item-key)))))

(defn toggle-excluded
  "Leave the change chosen out of the merge or update, or take it back
  in, with the layers folded under it. The change decides for them: a
  layer added under it since it was left out is not in the selection."
  [{:keys [item model excluded]}]
  (when (and (some? item) (brc/selectable-item? item))
    (st/emit! (dwb/toggle-diff-excluded
               (brc/row-keys item (get (:cascades model) (dwcp/item-key item)))
               (contains? excluded (:key item))))))

(defn diff->json
  "The text of the file the diff `diff` is downloaded as. The ids are
  written as plain text: `clj->js` writes the object that holds each one."
  [diff]
  (json/encode (select-keys diff [:stats :changes :conflicts :copies])
               :key-fn #(if (keyword? %) (name %) (str %))
               :indent 2))

(defn export-diff
  "Download the diff of the comparison as a JSON file named after the
  branch."
  [{:keys [branch diff]}]
  (dom/trigger-download (str (:name branch) "-diff.json")
                        (wapi/create-blob (diff->json diff) "application/json")))

;; --- Deciding a conflict

(defn pick-attrs
  "Keep `side` for the properties `attrs` of the conflict chosen: the ones
  a question of it asks about at once (`brc/conflict-choices`)."
  [{:keys [item res by-hand]} attrs side]
  (when (some? item)
    (let [id (:id item)]
      (st/emit! (dwb/set-conflict-resolutions
                 {id (reduce #(brc/choose-attr item %1 %2 side) res attrs)}
                 {id (brc/picked-by-hand (get by-hand id) attrs side)})))))

(defn choose-side
  "Keep `side` for the whole conflict chosen."
  [{:keys [item]} side]
  (when (some? item)
    (st/emit! (dwb/set-conflict-resolutions {(:id item) side} {(:id item) side}))))

(defn keep-rest
  "Keep `side` for every conflict but the ones the user picked by hand,
  which stay as they are; the edits one side made alone stay with the
  side that made them."
  [{:keys [conflicts by-hand]} side]
  (st/emit! (dwb/set-conflict-resolutions
             (into {}
                   (map (fn [{:keys [id] :as conflict}]
                          [id (brc/keep-rest conflict (get by-hand id) side)]))
                   (:conflicts conflicts)))))

(defn pending-target
  "Where the next key goes from the conflict chosen: `{:key item-key}`
  for the next conflict, going round, that waits for a choice, or nil
  when no other one waits. The conflict chosen is left even when some of
  its properties still wait: a choice made on it stays, and the round
  comes back to it."
  [{:keys [rows selected resolutions]}]
  (when-let [item-key (brc/next-pending rows selected
                                        #(bm/conflict-resolved? % (get resolutions (:id %))))]
    {:key item-key}))

(defn- go-to-target
  [target]
  (when (some? target)
    (st/emit! (dwcp/select (:key target)))))

(defn next-pending
  "Go to the next conflict that waits for a choice."
  [comparison]
  (go-to-target (pending-target comparison)))

;; --- The bar at the bottom of the canvas

(defn- on-exit
  []
  (st/emit! (dwcp/exit)))

(defn- on-back
  []
  (st/emit! (dwcp/back-to-compare)))

(defn- on-resolve
  []
  (st/emit! (dwcp/start-resolve)))

(defn- on-apply
  []
  (st/emit! (dwcp/apply-resolutions)))

(defn- apply-action
  "The action that applies the kept changes to main, or nil while there
  is none to apply."
  [branch excluded kept]
  (when (pos? kept)
    {:id :apply
     :label (tr "workspace.branches.compare.action.apply" (i18n/c kept))
     :icon i/git-branch
     :merge true
     :on-click #(brc/open-apply-dialog branch excluded)}))

(defn- request-review-action
  [branch]
  {:id :request-review
   :label (tr "workspace.branch-review.menu.request-review")
   :icon i/git-pull-request-create-arrow
   :on-click #(modal/show! :create-branch-review {:branch branch})})

(defn reviewer?
  "Whether `profile-id` is asked to review `review`."
  [review profile-id]
  (boolean (and (some? profile-id)
                (some #(= profile-id (:profile-id %)) (:reviews review)))))

(defn- review-action
  [review]
  {:id :review
   :label (tr "workspace.review.submit")
   :icon i/git-pull-request-arrow
   :on-click #(modal/show! :branch-review-verdict {:pr review})})

(defn- compare-bar
  [{:keys [branch status incoming model viewed excluded writable reviews review profile-id]}]
  (let [{:keys [counted decisions kept left-out]} model
        loaded?    (= status :loaded)
        total      (count counted)
        viewed-n   (count (filter #(contains? viewed (dwcp/item-key %)) counted))]
    {:icon   (if incoming i/arrow-down i/git-compare-arrows)
     :title  (if (and incoming loaded?)
               (tr "workspace.branches.banner.status.behind" (i18n/c total))
               (tr "workspace.compare.bar.comparing-main"))
     ;; listing main's changes, the title already counts them
     :detail (cond
               (= status :error) (tr "workspace.branches.compare.error")
               (not loaded?)     (tr "workspace.branches.compare.loading")
               :else
               (str/join " - "
                         (remove nil?
                                 [(when-not incoming
                                    (tr "workspace.branches.compare.footer-changes" (i18n/c total)))
                                  (when (pos? left-out)
                                    (tr "workspace.branches.compare.footer.left-out" (i18n/c left-out)))
                                  (when (pos? viewed-n)
                                    (tr "workspace.branches.compare.footer.viewed"
                                        (str viewed-n) (str total)))])))
     :progress (when loaded?
                 (tr "workspace.branches.compare.footer.viewed" (str viewed-n) (str total)))
     :exit   {:label (tr "workspace.compare.bar.exit") :icon i/close :on-click on-exit}
     ;; an action the user cannot take is not offered: the server
     ;; would refuse it
     :action (cond
               (or (not loaded?) (not writable))
               nil

               (pos? decisions)
               {:label (tr "workspace.branches.compare.action.resolve" (i18n/c decisions))
                :icon i/git-merge-conflict
                :on-click on-resolve}

               ;; no update is offered while there is no change of main
               ;; to take
               incoming
               (when (pos? kept)
                 {:label (tr "workspace.branches.compare.action.update" (i18n/c kept))
                  :icon i/status-update
                  :on-click #(brc/confirm-update! branch excluded)})

               ;; a reviewer of the open review gives the verdict
               (and reviews (some? review) (reviewer? review profile-id))
               (review-action review)

               ;; a branch without a review asks for one first: applying
               ;; stays one step away, as the secondary action. With
               ;; nothing to apply there is nothing to review
               (and reviews (nil? review))
               (when (pos? kept) (request-review-action branch))

               :else
               (apply-action branch excluded kept))
     :secondary (when (and loaded? writable (zero? decisions) (not incoming)
                           reviews (nil? review))
                  (apply-action branch excluded kept))}))

(defn- resolve-bar
  "The bar while the conflicts are resolved. The choices are always
  applied to the branch, never merged into main
  (`dwcp/apply-resolutions`), so anybody who edits the branch can apply
  them."
  [{:keys [conflicts writable]}]
  (let [total    (count (:conflicts conflicts))
        decided  (count (:decided conflicts))
        done?    (and (pos? total) (= total decided))]
    {:icon    (if done? i/tick i/triangle-alert)
     :warning (not done?)
     :title   (if done?
                (tr "workspace.compare.bar.all-decided")
                (tr "workspace.branches.banner.status.conflicts" (i18n/c total)))
     :detail  (tr "workspace.compare.bar.decided" (str decided) (str total))
     :progress (tr "workspace.compare.bar.decided" (str decided) (str total))
     :exit    {:label (tr "workspace.compare.bar.back") :icon i/arrow-left :on-click on-back}
     :action  (when writable
                {:label (tr "workspace.branches.conflicts.apply-to-branch")
                 :icon i/git-branch
                 ;; nothing is applied until every conflict has a choice
                 :disabled (not done?)
                 :on-click on-apply})}))

(defn bar
  "What the bar at the bottom of the canvas says and offers in the
  compare mode, for the banner that draws it: its `:icon` (a `:warning`
  one while conflicts wait), `:title` and `:detail`, the `:progress` of
  the review or of the decisions, the way out (`:exit`, drawn as its
  `:icon` alone, its `:label` in a tooltip), the main `:action` and a
  `:secondary` one, each `{:label :on-click}` with `:disabled` and
  `:icon`. An
  action that merges into main says so (`:merge`), as not everybody may
  merge."
  [comparison]
  (if (= :resolve (:phase comparison))
    (resolve-bar comparison)
    (compare-bar comparison)))
