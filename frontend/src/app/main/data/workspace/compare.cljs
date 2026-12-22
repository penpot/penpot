;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.compare
  "Data layer of the compare mode: the open branch against main, on the
  canvas. The left sidebar lists the changes, the right one shows the
  change chosen, and the canvas marks them where they are. The conflicts
  of a merge or an update are resolved in the same mode.

  `:workspace-compare` is the mode, and its presence makes the workspace
  read-only (`app.main.data.changes/commit-changes`):

    {:branch    the branch row compared (`:id`, `:name`, `:branch-file-id`)
     :phase     :compare | :resolve
     :view      :highlight | :side
     :side-mode how the side by side view places main (`side-modes`):
                at the spot of the page the branch shows (`:linked`),
                or moved so the change chosen sits at the same spot of
                its half (`:aligned`). The last one picked is kept in
                the browser and comes back on every comparison
     :main-extent the rect of the page as main has it, while main is
                beside the branch: fitting the whole page takes it in
                (`app.main.data.workspace.zoom/zoom-to-fit-all`)
     :hidden    true while the changes are hidden on the canvas
     :selected  the key of the change or conflict chosen (`item-key`)
     :hovered   the key of the change or conflict under the pointer, and
     :hovered-from where the pointer is: its row (`:list`) or its layer
                (`:canvas`)
     :peek      true while the canvas shows main in place of the branch
     :filter    the filter of the list, one of `filters`
     :since     inside a branch review, the layers saved since it opened,
                by id, each with who saved it last and when (`since-review`)
     :select-id the layer whose change the list opens on, once the diff
                is in
     :collapsed the ids of the groups folded in the list
     :counts    how many changes each direction lists, once it loaded
     :other-changes the changes of the direction the diff does not list,
                once they loaded (`watch-events`): main is the branch
                without its own changes and with the ones main made
     :other-conflicts the conflicts that direction lists, which its tab
                counts before it is shown}

  The diff itself, its direction, the per-change selection, the review
  marks and the conflict choices stay in `:workspace-branch-diff`
  (`app.main.data.workspace.branches`)."
  (:require
   [app.common.data :as d]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.workspace.branch-reviews :as dwbr]
   [app.main.data.workspace.branches :as dwb]
   [app.main.data.workspace.drawing.common :as dwdc]
   [app.main.data.workspace.review :as dwrv]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.viewport-wasm :as dwvw]
   [app.main.data.workspace.zoom :as dwz]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(def views
  "The ways the canvas shows the changes: marked on the branch
  (`:highlight`), or with main beside it (`:side`), main on the first
  half of the canvas and the branch on the second."
  #{:highlight :side})

(def side-modes
  "How the side by side view places main: at the spot of the page the
  branch shows (`:linked`), or moved so the change chosen sits at the
  same spot of its half as on the branch (`:aligned`)."
  #{:linked :aligned})

(def filters
  #{:all :since-review :added :modified :deleted :conflict :not-viewed :left-out})

(def ^:private side-mode-storage-key
  ::side-mode)

(defn- get-stored-side-mode
  "The side mode picked last in this browser, `:linked` when none is
  kept or what is kept is no side mode."
  []
  (let [side-mode (get @storage/user side-mode-storage-key)]
    (if (contains? side-modes side-mode) side-mode :linked)))

(defn comparing?
  [state]
  (some? (:workspace-compare state)))

;; --- Entries

(def item-key
  "The key a change or a conflict is chosen and marked as viewed by
  (`dwb/item-key`)."
  dwb/item-key)

(def get-conflicts
  "The conflicts to resolve for a branch (`dwb/get-conflicts`)."
  dwb/get-conflicts)

(defn item-rect
  "Where the layer of entry `item` is on its page, as a rect: its place in
  `objects` (the page as the open file has it), or the place the diff
  gives for a layer the open file lacks. Nil for an entry that is no
  layer or has no place."
  [objects item]
  (when (= :shape (:kind item))
    (let [shape (or (get objects (:id item))
                    (:shape item)
                    (:branch item)
                    (:source item))
          {:keys [x y width height]} (or (:selrect shape) shape)]
      (when (and (number? x) (number? y) (number? width) (number? height))
        {:x x :y y :width width :height height}))))

(defn- find-item
  [state item-key']
  (let [diff-st (:workspace-branch-diff state)
        attempt (:workspace-branch-conflicts state)]
    (->> (concat (get-in diff-st [:diff :changes])
                 (get-conflicts attempt diff-st (:branch-id diff-st)))
         (d/seek #(= item-key' (item-key %))))))

;; --- Viewport

(defn- side-view?
  [state]
  (= :side (get-in state [:workspace-compare :view])))

(defn- centered-vbox
  "`vbox` with `rect` in the middle of the canvas, or of its second half
  when main takes the first one (`side?`)."
  [vbox {:keys [x y width height]} side?]
  (assoc vbox
         :x (- (+ x (/ width 2)) (* (:width vbox) (if side? 0.75 0.5)))
         :y (- (+ y (/ height 2)) (/ (:height vbox) 2))))

(defn- center-on-rect
  "Take the viewport to `rect`, at the zoom it has."
  [rect]
  (ptk/reify ::center-on-rect
    ptk/UpdateEvent
    (update [_ state]
      (if (dwvw/render-context-lost? state)
        state
        (update-in state [:workspace-local :vbox] centered-vbox rect (side-view? state))))

    ;; the WASM render keeps its own view: without this the canvas stays
    ;; where it was and the marks, which follow the store, go alone
    ptk/EffectEvent
    (effect [_ state _]
      (dwvw/maybe-sync-workspace-local-viewport! state))))

(defn- go-to-item
  "Take the canvas to the layer of `item`: to its page first when it is on
  another one."
  [item]
  (ptk/reify ::go-to-item
    ptk/WatchEvent
    (watch [_ state _]
      (let [page-id (:page-id item)
            rect    (item-rect (dsh/lookup-page-objects state page-id) item)]
        (if (nil? rect)
          (rx/empty)
          (rx/concat
           (if (not= page-id (:current-page-id state))
             (rx/of (rt/nav :workspace (assoc (rt/get-params state) :page-id page-id)
                            {::rt/replace true}))
             (rx/empty))
           (->> (rx/of (center-on-rect rect))
                (rx/observe-on :async))))))))

;; --- Entering and leaving

(defn enter
  "Compare `branch` with main on the canvas. The mode only opens on the
  branch itself: with another file open (main included) nothing happens.
  Options (`opts`): `:filter` the list starts with, `:since` the layers
  saved since a review opened (`since-review`), and `:select-id` the
  layer whose change the list opens on."
  ([branch] (enter branch nil))
  ([branch {:keys [filter since select-id]}]
   (assert (uuid? (:id branch)) "expected a branch row with a valid `:id`")
   (ptk/reify ::enter
     ptk/UpdateEvent
     (update [_ state]
       (if (= (:branch-file-id branch) (:current-file-id state))
         (assoc state :workspace-compare
                (cond-> {:branch    (select-keys branch [:id :name :branch-file-id])
                         :phase     :compare
                         :view      :highlight
                         :side-mode (get-stored-side-mode)
                         :hidden    false
                         :selected  nil
                         :filter    (or filter :all)
                         :collapsed #{}}
                  (some? since)     (assoc :since since)
                  (some? select-id) (assoc :select-id select-id)))
         state))

     ptk/WatchEvent
     (watch [_ state _]
       (if (comparing? state)
         (rx/of (modal/hide)
                (dwdc/clear-drawing)
                (dws/deselect-all true)
                (dwb/fetch-branch-diff (:id branch))
                ;; the bar offers what the open review leaves to do
                (dwbr/fetch-branch-reviews))
         (rx/empty))))))

(defn since-review
  "The layers the saves of the branch changed since the review opened,
  from its `activity` (`dwrv/fetch-activity`): by id, who saved each one
  last (`:profile-id`) and when (`:at`)."
  [activity]
  (into {}
        (map (fn [{:keys [id profile-id changed-at]}]
               [id {:profile-id profile-id :at changed-at}]))
        (:entries activity)))

(defn- review-branch
  "The branch of the review `pr`, shaped as a branch row for `enter`."
  [pr]
  {:id (:file-branch-id pr)
   :branch-file-id (:source-file-id pr)
   :name (:branch-name pr)})

(defn- open-review-changes
  [shape-id]
  (ptk/reify ::open-review-changes
    ptk/WatchEvent
    (watch [_ state _]
      (let [pr    (get-in state [:workspace-pr-preview :info])
            activity (:workspace-review-activity state)
            since (when (and (= (:id pr) (:pr-id activity))
                             (= :loaded (:status activity)))
                    (since-review activity))]
        (if (some? pr)
          (rx/of (enter (review-branch pr)
                        {:since since
                         ;; nothing new since the review opened: every change
                         :filter (if (seq since) :since-review :all)
                         :select-id shape-id}))
          (rx/empty))))))

(defn compare-review-changes
  "Look at the changes of the branch of the open review in the compare
  mode, the one every comparison uses, on what changed since the review
  opened (`:since-review`) and with the change of the layer `shape-id`
  chosen when there is one. The activity of the review says what is new:
  it is asked for again, so the latest saves count, and the mode opens
  once it answers (on every change when it cannot be had)."
  ([] (compare-review-changes nil))
  ([shape-id]
   (ptk/reify ::compare-review-changes
     ptk/WatchEvent
     (watch [_ state stream]
       (if-let [pr-id (get-in state [:workspace-pr-preview :info :id])]
         (rx/merge
          (->> stream
               (rx/filter dwrv/activity-answered?)
               (rx/take 1)
               (rx/map (fn [_] (open-review-changes shape-id))))
          (rx/of (dwrv/fetch-activity pr-id)))
         (rx/empty))))))

(defn exit
  "Leave the compare mode. The file was never touched, so there is
  nothing to restore: an unresolved merge or update attempt is dropped.
  The per-change selection stays (`dwb/get-left-out`), as the review
  marks do: what the user left out must not go in with an apply asked
  outside the mode."
  []
  (ptk/reify ::exit
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state :workspace-compare))

    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwb/close-conflict-resolutions)
             (dwdc/clear-drawing)))))

;; --- What the mode shows

(defn set-direction
  "Show the changes of the branch (`:branch->source`) or the ones the
  source has and the branch lacks (`:source->branch`)."
  [direction]
  (assert (contains? #{:branch->source :source->branch} direction) "expected a direction")
  (ptk/reify ::set-direction
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc
                     :phase :compare
                     :selected nil
                     :filter :all))

    ptk/WatchEvent
    (watch [_ state _]
      (if-let [branch-id (get-in state [:workspace-compare :branch :id])]
        (rx/of (dwb/fetch-branch-diff branch-id direction))
        (rx/empty)))))

(defn set-view
  [view]
  (assert (contains? views view) "expected a view")
  (ptk/reify ::set-view
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc :view view :hidden false))))

(defn set-side-mode
  "Place main beside the branch as `side-mode` says (one of
  `side-modes`), and keep it in the browser for the next comparison."
  [side-mode]
  (assert (contains? side-modes side-mode) "expected a side mode")
  (ptk/reify ::set-side-mode
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc :side-mode side-mode))

    ptk/EffectEvent
    (effect [_ state _]
      (when (comparing? state)
        (swap! storage/user assoc side-mode-storage-key side-mode)))))

(defn toggle-side-mode
  "Take the other side mode, while main is beside the branch."
  []
  (ptk/reify ::toggle-side-mode
    ptk/WatchEvent
    (watch [_ state _]
      (if (side-view? state)
        (rx/of (set-side-mode (if (= :aligned (get-in state [:workspace-compare :side-mode]))
                                :linked
                                :aligned)))
        (rx/empty)))))

(defn set-main-extent
  "Remember the rect of the page as main has it (`rect`), or none, for
  as long as main is beside the branch."
  [rect]
  (ptk/reify ::set-main-extent
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc :main-extent rect))))

(defn toggle-hidden
  "Hide the changes on the canvas, or show them again."
  []
  (ptk/reify ::toggle-hidden
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare update :hidden not))))

(defn set-filter
  "Keep in the list the changes `value` names (one of `filters`)."
  [value]
  (assert (contains? filters value) "expected a filter")
  (ptk/reify ::set-filter
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc :filter value))))

(defn set-count
  "Remember that `direction` lists `total` changes, so its tab can say so
  while the other direction is the one shown."
  [direction total]
  (ptk/reify ::set-count
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc-in [:counts direction] total))))

(defn toggle-group
  "Fold the group `id` of the list, or unfold it."
  [id]
  (ptk/reify ::toggle-group
    ptk/UpdateEvent
    (update [_ state]
      (d/update-in-when state [:workspace-compare :collapsed]
                        #(if (contains? % id) (disj % id) (conj % id))))))

(defn select
  "Choose the change or conflict `item-key`. The canvas goes to its layer,
  on whatever page it is, unless `travel` is false: a change chosen on
  the canvas is already in sight."
  ([item-key] (select item-key nil))
  ([item-key {:keys [travel] :or {travel true}}]
   (ptk/reify ::select
     ptk/UpdateEvent
     (update [_ state]
       (d/update-when state :workspace-compare assoc
                      :selected item-key))

     ptk/WatchEvent
     (watch [_ state _]
       (let [item (when travel (find-item state item-key))]
         ;; the detail of the change takes the right sidebar back from
         ;; the comments, which a commenting tool had put there
         (if (some? item)
           (rx/of (dwdc/clear-drawing)
                  (go-to-item item))
           (rx/of (dwdc/clear-drawing))))))))

(defn set-hovered
  "Take the change or conflict `item-key` as the one under the pointer,
  or none: the canvas marks it beside the one chosen, and the list shows
  its row. `from` says where the pointer is, on the row (`:list`) or on
  the layer (`:canvas`): each one only lets go what it took, so the
  pointer leaving the canvas for the list does not undo the row it
  reaches."
  [item-key from]
  (assert (contains? #{:list :canvas} from) "expected `:list` or `:canvas`")
  (ptk/reify ::set-hovered
    ptk/UpdateEvent
    (update [_ state]
      (let [mode (:workspace-compare state)]
        (cond
          (nil? mode)
          state

          (some? item-key)
          (assoc state :workspace-compare
                 (assoc mode :hovered item-key :hovered-from from))

          (= from (:hovered-from mode))
          (assoc state :workspace-compare (dissoc mode :hovered :hovered-from))

          :else
          state)))))

(defn- get-hovered-layer
  "The key of the change or conflict whose layer is under the pointer."
  [state]
  (let [mode (:workspace-compare state)]
    (when (= :canvas (:hovered-from mode))
      (:hovered mode))))

(defn pick-hovered
  "Choose the change or conflict whose layer is under the pointer, or
  none on any other spot of the canvas, where every change is marked
  again. The canvas stays where it is: the layer is in sight."
  []
  (ptk/reify ::pick-hovered
    ptk/WatchEvent
    (watch [_ state _]
      (if (comparing? state)
        (rx/of (select (get-hovered-layer state) {:travel false}))
        (rx/empty)))))

(defn toggle-selected
  "Choose the change or conflict `item-key`, or none when it is the one
  chosen: with none chosen the canvas marks them all again."
  [item-key]
  (ptk/reify ::toggle-selected
    ptk/WatchEvent
    (watch [_ state _]
      (rx/of (select (when (not= item-key (get-in state [:workspace-compare :selected]))
                       item-key))))))

(defn fit-selected
  "Zoom to the layer of the change or conflict chosen, as the workspace
  does with the selection: the layer is not selected here, so that
  shortcut finds nothing. Main beside the branch leaves half the canvas
  to fit it in."
  []
  (ptk/reify ::fit-selected
    ptk/UpdateEvent
    (update [_ state]
      (let [item  (find-item state (get-in state [:workspace-compare :selected]))
            rect  (when (= (:page-id item) (:current-page-id state))
                    (item-rect (dsh/lookup-page-objects state) item))
            side? (side-view? state)]
        (if (or (nil? rect) (dwvw/render-context-lost? state))
          state
          (update state :workspace-local dwz/fit-rect rect 40 side?))))

    ptk/EffectEvent
    (effect [_ state _]
      (dwvw/maybe-sync-workspace-local-viewport! state))))

(defn fit-hovered
  "Choose the change or conflict whose layer is under the pointer and
  zoom to it."
  []
  (ptk/reify ::fit-hovered
    ptk/WatchEvent
    (watch [_ state _]
      (if-let [item-key (get-hovered-layer state)]
        (rx/of (select item-key {:travel false})
               (fit-selected))
        (rx/empty)))))

(defn set-peek
  "Show main on the canvas in place of the branch, or the branch again."
  [peek]
  (ptk/reify ::set-peek
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc :peek (boolean peek)))))

(defn edit-layer
  "Leave the compare mode with the layer of `item` selected and in sight."
  [item]
  (ptk/reify ::edit-layer
    ptk/WatchEvent
    (watch [_ _ _]
      (rx/concat
       (rx/of (exit)
              (go-to-item item))
       (->> (rx/of (dws/select-shape (:id item)))
            (rx/observe-on :async))))))

;; --- Resolving conflicts

(defn start-resolve
  "Resolve the conflicts of the branch with main on its canvas. They are
  always resolved in the direction of an update from main: the choices
  are applied to the branch, which merges or applies clean afterwards.
  With the set an update just returned in the store
  (`dwb/open-conflict-resolutions`), those are the ones resolved; with
  the branch file not open yet, it opens first and the mode follows
  (`watch-events`)."
  []
  (ptk/reify ::start-resolve
    ptk/UpdateEvent
    (update [_ state]
      (let [attempt (:workspace-branch-conflicts state)
            branch  (or (get-in state [:workspace-compare :branch])
                        (:branch attempt))]
        (if (= (:branch-file-id branch) (:current-file-id state))
          (-> state
              (d/update-when :workspace-branch-conflicts dissoc :pending)
              (update :workspace-compare
                      (fn [mode]
                        (merge {:view :highlight
                                :side-mode (get-stored-side-mode)
                                :hidden false
                                :filter :all
                                :collapsed #{}}
                               mode
                               {:branch   (select-keys branch [:id :name :branch-file-id])
                                :phase    :resolve
                                :selected nil}))))
          ;; the conflicts wait for their branch file to open
          (d/update-when state :workspace-branch-conflicts assoc :pending true))))

    ptk/WatchEvent
    (watch [_ state _]
      (let [attempt   (:workspace-branch-conflicts state)
            diff-st   (:workspace-branch-diff state)
            branch    (get-in state [:workspace-compare :branch])
            direction :source->branch]
        (cond
          ;; the conflicts belong to a branch that is not the open file
          (and (nil? branch) (uuid? (get-in attempt [:branch :branch-file-id])))
          (rx/of (dwb/open-branch (get-in attempt [:branch :branch-file-id])))

          (nil? branch)
          (rx/empty)

          ;; the diff backs the sides of each conflict, so it is the one
          ;; of the direction resolved
          (or (not= (:id branch) (:branch-id diff-st))
              (not= direction (:direction diff-st)))
          (rx/of (modal/hide)
                 (dwdc/clear-drawing)
                 (dws/deselect-all true)
                 (dwb/fetch-branch-diff (:id branch) direction))

          :else
          (rx/of (modal/hide)))))))

(defn back-to-compare
  "Leave the conflicts unresolved and go back to the list of changes. The
  choices made so far are kept; the merge or update attempt is not."
  []
  (ptk/reify ::back-to-compare
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc
                     :phase :compare
                     :selected nil))

    ptk/WatchEvent
    (watch [_ _ _]
      (rx/of (dwb/close-conflict-resolutions)))))

(defn apply-resolutions
  "Apply the choices made for every conflict to the branch, as an update
  from main: the branch stays, now up to date with main, and the user
  goes on to merge or apply it. The per-change selection travels again:
  the one of the attempt that returned the conflicts, or the selection of
  the comparison when the user came from it."
  []
  (ptk/reify ::apply-resolutions
    ptk/WatchEvent
    (watch [_ state _]
      (let [diff-st   (:workspace-branch-diff state)
            attempt   (:workspace-branch-conflicts state)
            branch    (get-in state [:workspace-compare :branch])
            attempt   (when (= (:id branch) (:branch-id attempt)) attempt)
            conflicts (get-conflicts attempt diff-st (:id branch))
            ids       (into #{} (map :id) conflicts)
            res       (into {}
                            (filter (fn [[id _]] (contains? ids id)))
                            (:resolutions diff-st))
            excluded  (if (some? attempt)
                        (:excluded attempt)
                        (dwb/diff-excluded diff-st))]
        (rx/of (dwb/update-branch-from-main branch {:resolutions res
                                                    :excluded excluded}))))))

(defn- resume-resolve
  "Start resolving the conflicts that waited for the branch file to open."
  []
  (ptk/reify ::resume-resolve
    ptk/WatchEvent
    (watch [_ state _]
      (let [attempt (:workspace-branch-conflicts state)]
        (if (and (:pending attempt)
                 (= (get-in attempt [:branch :branch-file-id]) (:current-file-id state)))
          (rx/of (start-resolve))
          (rx/empty))))))

(defn- set-other-changes
  [{:keys [changes conflicts]}]
  (ptk/reify ::set-other-changes
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare assoc
                     :other-changes changes
                     :other-conflicts conflicts))))

(defn- fetch-other-changes
  "Load the changes of the direction the diff of the mode does not list.
  The diff of a direction carries the changes of one side alone, and main
  takes both to put together: the layers the branch changed as they
  were, and the ones main changed since as they are now. A failure
  leaves main without the second ones."
  []
  (ptk/reify ::fetch-other-changes
    ptk/UpdateEvent
    (update [_ state]
      (d/update-when state :workspace-compare dissoc :other-changes :other-conflicts))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [branch-id (get-in state [:workspace-compare :branch :id])
            diff-st   (:workspace-branch-diff state)
            direction (if (= :source->branch (:direction diff-st))
                        :branch->source
                        :source->branch)]
        (if (and (some? branch-id) (= branch-id (:branch-id diff-st)))
          (->> (rp/cmd! :get-file-branch-diff {:branch-id branch-id :direction direction})
               (rx/map set-other-changes)
               (rx/catch (fn [_] (rx/empty)))
               (rx/take-until
                (rx/filter #(or (ptk/type? ::fetch-other-changes %)
                                (ptk/type? ::exit %))
                           stream)))
          (rx/empty))))))

(defn watch-events
  "What the compare mode follows from outside it, until `stopper` emits.

  Every diff asked for brings the changes of its other direction with it
  (`fetch-other-changes`).

  Conflicts to resolve on the branch (`dwb/open-conflict-resolutions`)
  take the user to resolve them. The command can run with main open (from the list of branches),
  so the conflicts wait in the store while the branch file opens: once
  its context loads, the mode starts there.

  An apply that keeps the branch open leaves the mode when it is the
  compared branch (`dwb/branch-applied` names it): the changes it showed
  are in main now, and the branch stays the open file. The marker of
  another branch leaves the mode as it is."
  [stopper]
  (ptk/reify ::watch-events
    ptk/WatchEvent
    (watch [_ _ stream]
      (->> (rx/merge
            (->> stream
                 (rx/filter (ptk/type? ::dwb/branch-applied))
                 (rx/map (fn [event]
                           (let [branch-id (:branch-id (deref event))]
                             (ptk/reify ::exit-applied
                               ptk/WatchEvent
                               (watch [_ state _]
                                 (if (= branch-id (get-in state [:workspace-compare :branch :id]))
                                   (rx/of (exit))
                                   (rx/empty))))))))
            (->> stream
                 (rx/filter (ptk/type? ::dwb/fetch-branch-diff))
                 (rx/map (fn [_] (fetch-other-changes))))
            (->> stream
                 (rx/filter (ptk/type? ::dwb/open-conflict-resolutions))
                 (rx/map (fn [_] (start-resolve))))
            (->> stream
                 (rx/filter (ptk/type? ::dwb/set-branch-context))
                 (rx/take 1)
                 (rx/map (fn [_] (resume-resolve)))))
           (rx/take-until stopper)))))
