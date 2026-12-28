;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.main.data.workspace.tours
  "The engine of the guided tours: lays the scene in the practice file,
  walks the steps, and ticks their tasks by looking at the file itself.

  A definition whose tasks depend on anything else in the app state
  carries `:observe`, a function of that state whose result is the
  `:observed` of the world. It runs on every change of the state, so it
  must be pure, total, and cheap, and return a small map of plain values,
  which are compared by value.

  A tour runs in places, each one a file, and on the dashboard. `:home` is the
  practice file. A definition names the other files under `:places`, each
  with:

  - `:found?`: whether the open file plays the place, from the state and the
    tour. Pure, total, and cheap: it runs on every change of the state while
    an unknown file is open.
  - `:open`: from the world, the events that reach a place not known yet.
    Optional.
  - `:disposable`: the file was made for the tour, so it is deleted with the
    practice file. Any other file may be the reader's own. So the `:found?`
    of such a place must tie the open file to the files of the tour it
    receives, and once known the place is never given to another file.

  A place with `:name` and `:scene` needs none of those keys. The engine
  creates its file, called `:name`, beside the practice file when the reader
  first goes there, lays `:scene` in it on arrival, and deletes it with the
  practice file. The roles of all the scenes share one map.

  The browser storage holds the tour, which all tabs share, and the state of
  a tab holds a copy. A tour is always resumed from the storage.

  `:dashboard` is a place of every tour, and no definition declares it: the
  dashboard of the team that holds the practice file. It has no file of its
  own, so no scene, no needs, no undo history, and nothing to delete. A step
  or a task names it as any other place. There the visit ends when the
  dashboard closes, as it ends in a file when the file closes, and the world
  has no objects. The tour shows on the dashboard at a step that happens
  there or asks something there, and at the step that the reader goes on to
  from there. `:on-dashboard` keeps that, for the dashboard to know without
  this namespace.

  A tour whose first step is at the dashboard also says so in the catalog.
  Its scene waits for the first visit to the practice file, and laying it
  leaves the reader at the step they came with, which may be any.

  A step happens in its `:place`, and a task is asked in its own `:place`,
  by default the one of the step.

  The reader may skip an exercise that a later step builds on. So the tour
  names what its steps build on under `:needs`, each with:

  - `:met?`: whether the world has it. Pure and total.
  - `:make`: from the world, the events that bring it about. They run only
    while `:met?` is false.
  - `:place`: where it is made, `:home` by default.

  A step lists the `:needs` it builds on, each after the ones it relies on.
  Entering the step makes those of the open place, even when the step happens
  in another one: the reader is about to leave for it. Those of other places
  were made there.

  `:solve` is undone through the undo history. A step whose `:solve` does
  more, such as publishing the file, carries `:undo`, a function of the
  world and of the world before the solution whose events take back the rest.
  On the dashboard, only a step with `:undo` offers to undo its solution.
  The step is given back once its tasks no longer hold, so `:undo` also
  closes a dialog that a task looks at.

  Besides the keys the UI reads, the `:tour` map in the state holds:
  - `:visit`: id of the current visit to a step. Deferred work carries it
    and does nothing once the reader has moved on.
  - `:entered`: the `:enter` events of the step ran. Until then the
    workspace still shows the previous step, so nothing is ticked.
  - `:preparing`: the needs of the step are being made.
  - `:traveling`: the file of a place is being created.
  - `:solution`: what the workspace was before \"Show me\", and the history
    entry it left."
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.files.changes-builder :as pcb]
   [app.common.types.shape.layout :as ctl]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.common :as dcm]
   [app.main.data.dashboard :as dd]
   [app.main.data.event :as ev]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.tours :as dtr]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.drawing.common :as dwdc]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.tours.component-swap :as component-swap]
   [app.main.data.workspace.tours.design-tokens :as design-tokens]
   [app.main.data.workspace.tours.shared-library :as shared-library]
   [app.main.data.workspace.tours.stroke-per-side :as stroke-per-side]
   [app.main.data.workspace.tours.world :as world]
   [app.main.data.workspace.undo :as dwu]
   [app.main.features :as features]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [app.util.globals :as ug]
   [beicon.v2.core :as rx]
   [beicon.v2.operators :as rxo]
   [okulary.core :as l]
   [potok.v2.core :as ptk]))

(def definitions
  {:stroke-per-side stroke-per-side/tour
   :design-tokens   design-tokens/tour
   :shared-library  shared-library/tour
   :component-swap  component-swap/tour})

(def ^:private poll-ms 50)

;; Longest wait for the work an event started. A slow font must not hold
;; the tour, so the wait ends without failing.
(def ^:private settle-limit-ms 3000)

(def ^:private save-limit-ms 10000)

;; Longest wait for one need. Longer than for a solution: a need may take
;; several requests, and nobody can press the button again.
(def ^:private need-limit-ms 10000)

;; --- PURE HELPERS

(defn- get-definition
  [state]
  (get definitions (dm/get-in state [:tour :id])))

(defn- get-world
  "The world as the running tour observes it."
  [state]
  (world/get-world state (:observe (get-definition state))))

(defn- on-dashboard?
  "True while the tour runs on the dashboard. `resume-tour` takes it there,
  and it leaves with the dashboard. The state may still name the last file
  that was open, so that says nothing."
  [state]
  (= :dashboard (dm/get-in state [:tour :place])))

(defn- tour-open?
  "True when what is open is the place the tour is at."
  [state]
  (or (on-dashboard? state)
      (let [tour  (:tour state)
            place (dtr/get-place tour (:current-file-id state))]
        (and (some? place)
             (= place (:place tour))))))

(defn- clamp-step
  [definition index]
  (-> index (max 0) (min (dec (count (:steps definition))))))

(defn- get-step
  [definition tour]
  (nth (:steps definition) (:step tour)))

(defn- get-step-place
  [step]
  (:place step :home))

(defn- asked-in?
  "True when `task` of `step` is asked in `place`."
  [step place task]
  (= place (:place task (get-step-place step))))

(defn- in-step-place?
  "True when the tour is where its current step happens."
  [definition tour]
  (= (:place tour) (get-step-place (get-step definition tour))))

(defn- note-dashboard
  "`tour` saying whether it has something to show on the dashboard. A reader
  who moves on from there still sees the step, which offers to go to its
  file. One who comes from a file in the middle of a tour is left alone."
  [definition tour]
  (let [step (get-step definition tour)]
    (assoc tour :on-dashboard
           (or (= :dashboard (:place tour))
               (= :dashboard (get-step-place step))
               (boolean (some #(asked-in? step :dashboard %) (:tasks step)))))))

(defn- made-place?
  "True when the engine creates the file of the place `key`."
  [definition key]
  (some? (dm/get-in definition [:places key :scene])))

(defn- get-needs-here
  "Keys of the needs of the current step that are made in the open place."
  [definition tour]
  (filterv #(= (:place tour) (dm/get-in definition [:needs % :place] :home))
           (:needs (get-step definition tour))))

(defn- need-met?
  [state key]
  (let [met? (dm/get-in (get-definition state) [:needs key :met?])]
    (met? (get-world state))))

(defn- visiting?
  "True while the reader is still at the step of `visit`, in the same place."
  [state visit]
  (let [tour (:tour state)]
    (and (= :running (:status tour))
         (= visit (:visit tour)))))

(defn visit-step
  "`tour` at the step `index`, or at the nearest one, with nothing done in
  it yet."
  [definition tour index]
  (-> tour
      (assoc :step (clamp-step definition index)
             :done #{}
             :hint false
             :shown false
             :visit (uuid/next))
      (dissoc :entered :preparing :solution)))

(defn- resume-visit
  "`tour` as a reload finds it: at the same step, with its ticks, but with
  no history to undo a solution from."
  [definition tour]
  (-> (visit-step definition tour (:step tour))
      (assoc :done (:done tour)
             :hint (:hint tour))))

(defn evaluate-step
  "The tour of `world` with the tasks of `step` ticked as the world stands.
  A latched task keeps its tick, and so does a task asked in another place.
  The step is complete once all of its tasks hold at the same time, and
  stays so."
  [step world]
  (let [tour  (:tour world)
        tasks (:tasks step)
        place (:place world :home)
        done  (into #{}
                    (comp (filter (fn [{:keys [id done? latch] :as task}]
                                    (let [ticked (contains? (:done tour) id)]
                                      (if (asked-in? step place task)
                                        (or (and latch ticked) (done? world))
                                        ticked))))
                          (map :id))
                    tasks)]
    (cond-> (assoc tour :done done)
      (and (seq tasks) (= (count done) (count tasks)))
      (update :complete (fnil conj #{}) (:id step)))))

(defn- tasks-done?
  "True when every task of `step` that is asked in the open place holds now.
  A solution cannot answer for the others."
  [step tour]
  (every? (fn [task]
            (or (not (asked-in? step (:place tour) task))
                (contains? (:done tour) (:id task))))
          (:tasks step)))

(defn- step-complete?
  [step tour]
  (or (empty? (:tasks step))
      (contains? (:complete tour) (:id step))))

(defn- away?
  "True when the reader has nothing left to do for the current step in the
  open place, and the step happens in another one."
  [definition tour]
  (let [step  (get-step definition tour)
        tasks (:tasks step)]
    (and (= :running (:status tour))
         (not (in-step-place? definition tour))
         (not (and (seq tasks) (step-complete? step tour)))
         (tasks-done? step tour))))

(defn- get-history-mark
  "Identifies the point of the undo history the file is at."
  [state]
  (let [{:keys [items index]} (:workspace-undo state)
        index                 (or index (dec (count items)))]
    (if (neg? index)
      :start
      (dm/get-in items [index :history-id]))))

(defn- solution-replaced?
  "True when the reader undid the solution or edited after it, so undoing
  would not give back exactly the solution."
  [state]
  (let [solution (dm/get-in state [:tour :solution])]
    (and (some? solution)
         (not (:pending solution))
         ;; Then it is the engine that moves the history.
         (not (:undoing solution))
         (not= (:after solution) (get-history-mark state)))))

(defn- withdraw-solution
  [tour]
  (-> tour
      (assoc :shown false)
      (dissoc :solution)))

(defn- get-progress
  "The tour of `state` with its tasks ticked as `world` stands."
  [state world]
  (let [tour (:tour state)]
    (if (and (= :running (:status tour))
             (:entered tour))
      (evaluate-step (get-step (get-definition state) tour)
                     (assoc world :tour tour))
      tour)))

(defn- needs-scene?
  "True for a file that the engine has just created, and for one closed
  before its scene was saved."
  [state]
  (let [{:keys [status place places]} (:tour state)
        {:keys [file-id page-id]}     (get places place)]
    (and (or (= :home place)
             (made-place? (get-definition state) place))
         (or (= :pending status)
             (and (= :running status)
                  (<= (count (dsh/lookup-page-objects state file-id page-id)) 1))))))

(defn- file-ready?
  "True when the page of the open place can be edited, measured, and
  zoomed. Where the step has nothing to prepare, it is enough that the file
  is loaded."
  [state]
  (let [{:keys [place places] :as tour} (:tour state)
        {:keys [file-id page-id]}       (get places place)
        definition                      (get-definition state)]
    (and (tour-open? state)
         (= file-id (:workspace-ready state))
         (or (not (or (needs-scene? state)
                      (in-step-place? definition tour)
                      (seq (get-needs-here definition tour))))
             (and (= page-id (:current-page-id state))
                  (contains? (dsh/lookup-page-objects state) uuid/zero)
                  (some? (dm/get-in state [:workspace-local :vbox]))
                  (true? (dm/get-in state [:permissions :can-edit]))
                  (or (not (features/active-feature? state "render-wasm/v1"))
                      (and (wasm.api/initialized?)
                           (not @wasm.api/shapes-loading?))))))))

(defn- place-ready?
  "True when the step can be entered. The dashboard has nothing to wait for:
  its files may still load, and the card finds them when they come."
  [state]
  (or (on-dashboard? state)
      (file-ready? state)))

(defn- settled?
  "True when no layout, text, or token work is in flight."
  [state]
  (and (not (wrf/pending?))
       (empty? (dm/get-in state [:workspace-undo :actions]))))

(defn- idle?
  "True when, besides, no undo transaction is open."
  [state]
  (and (settled? state)
       (nil? (dm/get-in state [:workspace-undo :transaction]))))

(defn- editing?
  [state]
  (some? (dm/get-in state [:workspace-local :edition])))

;; --- STREAM HELPERS

(defn- wait-until
  "Emits once `ready?` holds for the state, first checked after `start-ms`,
  or once `limit-ms` have passed when it is not nil. Polls, because part of
  what it waits for lives outside the store."
  [ready? start-ms limit-ms]
  (->> (rx/timer start-ms poll-ms)
       (rx/filter (fn [tick]
                    (or (ready? @st/state)
                        (and (some? limit-ms)
                             (>= (* tick poll-ms) limit-ms)))))
       (rx/take 1)))

(defn- from-events
  "A stream of what a function of a definition returned: events, or nil."
  [events]
  (rx/from (into [] (filter some?) events)))

(defn- tour-event
  [name tour]
  (ev/event {::ev/name name
             ::ev/origin (if (= :dashboard (:place tour))
                           "dashboard:tour"
                           "workspace:tour")
             :tour (d/name (:id tour))
             :step (:step tour)}))

(defn- stop-editing-first
  "Undo and tokens refuse to work while a shape is in edition mode."
  [event]
  (rx/concat
   (rx/of :interrupt (dwe/clear-edition-mode))
   (->> (rx/timer 100)
        (rx/map (constantly event)))))

(defn- watch-leave
  "Emits when the open place closes: the file, or the dashboard of a team."
  [stream]
  (rx/filter #(or (ptk/type? ::dw/finalize-workspace %)
                  (ptk/type? ::dd/finalize %))
             stream))

(defn- watch-closing
  "Emits when the open place closes, also with the browser tab."
  [stream]
  (rx/merge
   (watch-leave stream)
   (rx/from-event ug/window "pagehide")))

(defn- until-saved
  "Emits nothing and ends once the server has every change, or gives up."
  []
  (->> (dps/wait-persisted save-limit-ms)
       (rx/ignore)))

(defn- save-changes
  "Saves what the server does not have yet, because the next file may read
  this one from there. Nil when there is nothing to save."
  [state]
  (when-not (dps/terminal-status? (:persistence state))
    (rx/concat (rx/of ::dps/force-persist)
               (until-saved))))

(defn- get-project-id
  [state file-id]
  (or (dm/get-in state [:files file-id :project-id])
      (dm/get-in state [:profile :default-project-id])))

(defn- delete-file
  "Moves a file to the trash. The reader may have deleted it already."
  [file-id project-id]
  (->> (rp/cmd! :delete-file {:id file-id})
       (rx/map (fn [_] (dd/file-deleted project-id)))
       (rx/catch (fn [cause]
                   (if (= :not-found (:type (ex-data cause)))
                     (rx/empty)
                     (rx/throw cause))))))

;; --- STEPS

(defn- step-entered
  [visit]
  (ptk/reify ::step-entered
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (= visit (dm/get-in state [:tour :visit]))
        (update :tour #(-> %
                           (assoc :entered true)
                           (dissoc :preparing)))))))

(defn- enter-step
  "Prepares the workspace for the step of `visit`. In another place there is
  nothing to prepare, but the step counts as entered, so that the tasks
  asked there can tick."
  [visit]
  (ptk/reify ::enter-step
    ptk/WatchEvent
    (watch [_ state _]
      (let [tour (:tour state)]
        (when (= visit (:visit tour))
          (let [definition (get-definition state)
                enter      (when (in-step-place? definition tour)
                             (:enter (get-step definition tour)))]
            (rx/concat
             (when (some? enter)
               (from-events (enter (get-world state))))
             (->> (rx/of (step-entered visit))
                  (rx/observe-on :async)))))))))

(defn- needs-started
  [visit]
  (ptk/reify ::needs-started
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (visiting? state visit)
        (assoc-in [:tour :preparing] true)))))

(defn- make-need
  "The events that bring about the need `key`, until it is met or its time
  is over. It looks at the state when its turn comes: the needs before it
  may have met it. A need with no events to make it is not waited for."
  [visit key]
  (rx/defer
   (fn []
     (let [state @st/state]
       (if (or (not (visiting? state visit))
               (need-met? state key))
         (rx/empty)
         (let [make   (dm/get-in (get-definition state) [:needs key :make])
               events (into [] (filter some?) (make (get-world state)))]
           (if (empty? events)
             (rx/empty)
             (do
               (dtr/claim-file (:current-file-id state) visit)
               (rx/concat
                (rx/from events)
                (->> (wait-until #(or (not (visiting? % visit))
                                      (and (idle? %) (need-met? % key)))
                                 poll-ms
                                 need-limit-ms)
                     (rx/ignore)))))))))))

(defn- needs-made
  "Enters the step of `visit`. When the needs touched the undo history, whose
  entries were `items`, the history goes: the first undo of the reader would
  take a need back."
  [visit items]
  (ptk/reify ::needs-made
    ptk/WatchEvent
    (watch [_ state _]
      (when (visiting? state visit)
        (rx/of (when-not (identical? items (dm/get-in state [:workspace-undo :items]))
                 dwu/reinitialize-undo)
               (enter-step visit))))))

(defn- prepare-step
  "Enters the step of `visit` once its needs in the open place are met.
  Another tab on the same file may be meeting them, and what it did takes a
  save to arrive. So this tab first waits for that when it is `patient`, or
  when the other tab holds the claim, and then makes what is still missing."
  ([visit]
   (prepare-step visit false))
  ([visit patient]
   (ptk/reify ::prepare-step
     ptk/WatchEvent
     (watch [it state stream]
       (when (visiting? state visit)
         (let [file-id   (:current-file-id state)
               needs     (get-needs-here (get-definition state) (:tour state))
               needs-met (fn [state] (every? #(need-met? state %) needs))]
           (cond
             (needs-met state)
             (rx/of (enter-step visit))

             (or patient (not (dtr/claim-file file-id visit)))
             (->> (rx/concat
                   (rx/of (needs-started visit))
                   (->> (wait-until #(or (not (visiting? % visit))
                                         (needs-met %))
                                    poll-ms
                                    save-limit-ms)
                        (rx/map (fn [_] (prepare-step visit)))))
                  (rx/take-until (watch-closing stream)))

             (editing? state)
             (stop-editing-first it)

             :else
             (->> (rx/concat
                   (rx/of (needs-started visit))
                   (->> (rx/from needs)
                        (rx/mapcat #(make-need visit %)))
                   (rx/of (needs-made visit (dm/get-in state [:workspace-undo :items])))
                   ;; Until then, a tab that opens the file does not find
                   ;; the needs in it.
                   (until-saved))
                  (rx/take-until (watch-closing stream))
                  (rx/finalize #(dtr/release-file file-id visit))))))))))

(defn- enter-once-settled
  "Enters the step of `visit`. A solution of the step left behind may still
  be landing. See `prepare-step` for `patient`."
  [visit patient]
  (->> (wait-until idle? 0 settle-limit-ms)
       (rx/map (fn [_] (prepare-step visit patient)))))

(defn go-to-step
  [n]
  (let [visit (volatile! nil)]
    (ptk/reify ::go-to-step
      ptk/UpdateEvent
      (update [_ state]
        (if (= :running (dm/get-in state [:tour :status]))
          (let [definition (get-definition state)
                tour       (->> (visit-step definition (:tour state) n)
                                (note-dashboard definition))]
            (vreset! visit (:visit tour))
            (assoc state :tour tour))
          state))

      ptk/WatchEvent
      (watch [_ _ _]
        (when-let [visit @visit]
          (enter-once-settled visit false))))))

(def next-step
  (ptk/reify ::next-step
    ptk/WatchEvent
    (watch [_ state _]
      (when-let [definition (get-definition state)]
        (let [target (inc (dm/get-in state [:tour :step]))]
          (when (< target (count (:steps definition)))
            (rx/of (go-to-step target))))))))

(def prev-step
  (ptk/reify ::prev-step
    ptk/WatchEvent
    (watch [_ state _]
      (when (some? (get-definition state))
        (let [target (dec (dm/get-in state [:tour :step]))]
          (when (nat-int? target)
            (rx/of (go-to-step target))))))))

(defn- go-to-file
  [place]
  (dcm/go-to-workspace :team-id (:team-id place)
                       :file-id (:file-id place)
                       :page-id (:page-id place)))

(defn- go-to-drafts
  "Opens the project where `start-tour` leaves the practice files."
  [tour]
  (dcm/go-to-dashboard-files :team-id (dm/get-in tour [:places :home :team-id])
                             :project-id :default))

(defn- place-settled
  "Ends the creation of the place `key` of `tour`, with the `place` that
  holds or nil when there is none."
  [tour key place]
  (ptk/reify ::place-settled
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (dtr/same-tour? tour (:tour state))
        (update :tour #(cond-> (dissoc % :traveling)
                         (some? place)
                         (assoc-in [:places key] place)))))))

(defn- keep-file
  "Records `file` as the place `key` of `tour` and goes there, if the reader
  still waits for it. A file that the tour cannot use goes to the trash: the
  tour has ended meanwhile, or another tab made the place first."
  [tour key file]
  (let [made  (dtr/get-file-place (dm/get-in tour [:places :home :team-id]) file)
        place (dtr/store-place tour key made)
        used  (= made place)]
    (rx/concat
     (rx/of (when used
              (dd/file-created file))
            (place-settled tour key place))
     (when (and (some? place)
                (visiting? @st/state (:visit tour)))
       (rx/of (go-to-file place)))
     (when-not used
       (->> (delete-file (:id file) (:project-id file))
            (rx/ignore))))))

(defn- make-place
  "Creates the file of the place `key` beside the practice file and goes
  there. A second call while the file is being created does nothing. The
  scene waits for the arrival."
  [key]
  (let [accepted (volatile! false)]
    (ptk/reify ::make-place
      ptk/UpdateEvent
      (update [_ state]
        (vreset! accepted (not (dm/get-in state [:tour :traveling])))
        (assoc-in state [:tour :traveling] true))

      ptk/WatchEvent
      (watch [_ state _]
        (when @accepted
          (let [tour     (:tour state)
                home     (dm/get-in tour [:places :home])
                get-name (dm/get-in (get-definition state) [:places key :name])]
            (->> (rx/concat
                  (save-changes state)
                  (rx/defer
                   (fn []
                     (if (visiting? @st/state (:visit tour))
                       (->> (dtr/create-practice-file
                             state
                             {:team-id    (:team-id home)
                              :project-id (get-project-id state (:file-id home))
                              :title      (get-name)})
                            (rx/mapcat #(keep-file tour key %)))
                       (rx/of (place-settled tour key nil))))))
                 (rx/catch
                  (fn [cause]
                    (rx/concat
                     (rx/of (place-settled tour key nil))
                     (rx/throw cause)))))))))))

(def go-to-place
  "Opens the place of the current step."
  (ptk/reify ::go-to-place
    ptk/WatchEvent
    (watch [_ state _]
      (let [tour       (:tour state)
            definition (get-definition state)]
        (when (and (= :running (:status tour))
                   (not (in-step-place? definition tour)))
          (let [key    (get-step-place (get-step definition tour))
                place  (get (:places tour) key)
                open   (dm/get-in definition [:places key :open])
                travel (cond
                         (= :dashboard key) (go-to-drafts tour)
                         (some? place)      (go-to-file place))]
            (cond
              (some? travel)
              (rx/concat
               (save-changes state)
               (rx/defer
                (fn []
                  (if (visiting? @st/state (:visit tour))
                    (rx/of travel)
                    (rx/empty)))))

              (made-place? definition key)
              (rx/of (make-place key))

              (some? open)
              (from-events (open (get-world state))))))))))

(def toggle-hint
  (ptk/reify ::toggle-hint
    ptk/UpdateEvent
    (update [_ state]
      (d/update-in-when state [:tour :hint] not))))

;; --- SHOW ME

(defn- solution-started
  []
  (ptk/reify ::solution-started
    ptk/UpdateEvent
    (update [_ state]
      (update state :tour assoc
              :shown true
              :solution {:pending      true
                         :before       (get-history-mark state)
                         :world        (get-world state)
                         :complete     (dm/get-in state [:tour :complete])
                         :local        (:workspace-local state)
                         :layout       (:workspace-layout state)
                         :route-layout (:layout (rt/get-params state))}))))

(defn- solution-holds?
  "True when the workspace shows every task that it is asked for done."
  [state]
  (let [step (get-step (get-definition state) (:tour state))]
    (tasks-done? step (evaluate-step step (get-world state)))))

(defn- solution-settled
  "Notes where the history stands after the solution. A solution that did
  not solve the step is withdrawn, so the reader can ask for it again."
  [visit]
  (ptk/reify ::solution-settled
    ptk/UpdateEvent
    (update [_ state]
      (cond
        (or (not= visit (dm/get-in state [:tour :visit]))
            (not (dm/get-in state [:tour :shown])))
        state

        (solution-holds? state)
        (update-in state [:tour :solution]
                   (fn [solution]
                     (-> solution
                         (dissoc :pending)
                         (assoc :after (get-history-mark state)))))

        :else
        (update state :tour withdraw-solution)))))

(defn- solution-withdrawn
  []
  (ptk/reify ::solution-withdrawn
    ptk/UpdateEvent
    (update [_ state]
      (update state :tour withdraw-solution))))

(def show-solution
  (ptk/reify ::show-solution
    ptk/WatchEvent
    (watch [it state stream]
      (let [tour       (:tour state)
            definition (get-definition state)
            visit      (:visit tour)
            solve      (when (and (= :running (:status tour))
                                  (:entered tour)
                                  (not (:shown tour))
                                  (in-step-place? definition tour))
                         (:solve (get-step definition tour)))]
        (cond
          (nil? solve)
          nil

          (editing? state)
          (stop-editing-first it)

          :else
          (let [undo-id (when-not (on-dashboard? state)
                          (js/Symbol))]
            ;; The open transaction gathers the late commits too: a token
            ;; is applied only once its value is resolved.
            (->> (rx/concat
                  (rx/of (solution-started)
                         (tour-event "show-tour-solution" tour)
                         (when (some? undo-id)
                           (dwu/start-undo-transaction undo-id)))
                  (from-events (solve (get-world state)))
                  (->> (wait-until #(or (not= visit (dm/get-in % [:tour :visit]))
                                        (and (settled? %) (solution-holds? %)))
                                   poll-ms
                                   settle-limit-ms)
                       (rx/mapcat (fn [_]
                                    (rx/of (when (some? undo-id)
                                             (dwu/commit-undo-transaction undo-id))
                                           (solution-settled visit))))))
                 ;; The undo history goes with the file. What is left of a
                 ;; solution that moves the reader must not reach the next one.
                 (rx/take-until (watch-leave stream)))))))))

;; These follow the window and the reader, not the solution.
(def ^:private viewport-keys
  [:vbox :vport :zoom :zoom-inverse])

(defn- restore-local
  "The `local` from before the solution, seen from where the reader is now."
  [state local]
  (let [objects (dsh/lookup-page-objects state)]
    (-> local
        (merge (select-keys (:workspace-local state) viewport-keys))
        (assoc :selected (into (d/ordered-set)
                               (filter #(contains? objects %))
                               (:selected local))))))

(defn- keep-ticks-from-elsewhere
  "`tour` without the ticks of the open place."
  [definition {:keys [place done] :as tour}]
  (let [step (get-step definition tour)]
    (assoc tour :done (into #{}
                            (comp (remove #(asked-in? step place %))
                                  (map :id)
                                  (filter #(contains? done %)))
                            (:tasks step)))))

(defn- restore-workspace
  "`state` with the selection and the panels from before the solution, which
  the dashboard does not have."
  [state]
  (if (on-dashboard? state)
    state
    (let [{:keys [local layout]} (dm/get-in state [:tour :solution])]
      (assoc state
             :workspace-local (restore-local state local)
             :workspace-layout layout))))

(defn- give-step-back
  [state]
  (let [complete (dm/get-in state [:tour :solution :complete])]
    (-> (restore-workspace state)
        (update :tour withdraw-solution)
        (update :tour #(keep-ticks-from-elsewhere (get-definition state) %))
        ;; The new visit makes the watcher look again.
        (update :tour assoc
                :complete complete
                :visit (uuid/next)))))

(defn- solution-undone
  "Gives the step back to the reader. When the history refused to move, the
  solution is still there and stays on offer."
  []
  (ptk/reify ::solution-undone
    ptk/UpdateEvent
    (update [_ state]
      (if (= (dm/get-in state [:tour :solution :before])
             (get-history-mark state))
        (give-step-back state)
        state))))

(defn- solution-left?
  "True when a task asked in the open place holds because of the solution.
  Looks at the workspace as the reader would get it back: the selection and
  the panels of the solution do not count."
  [state]
  (let [{:keys [place solution]} (:tour state)
        step                     (get-step (get-definition state) (:tour state))
        before                   (:world solution)
        world                    (get-world (restore-workspace state))]
    (boolean
     (some (fn [{:keys [done?] :as task}]
             (and (asked-in? step place task)
                  (done? world)
                  (not (done? before))))
           (:tasks step)))))

(defn- undo-started
  []
  (ptk/reify ::undo-started
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:tour :solution :undoing] true))))

(defn- undo-ended
  "Gives the step of `visit` back to the reader, unless part of the solution
  is still there. Then the solution stays on offer. `moved` says that the
  history went back, so only the `:undo` of the step is left to try."
  [visit moved]
  (ptk/reify ::undo-ended
    ptk/UpdateEvent
    (update [_ state]
      (cond
        (not (visiting? state visit))
        state

        (and moved (not (solution-left? state)))
        (give-step-back state)

        :else
        (update-in state [:tour :solution]
                   (fn [solution]
                     (cond-> (dissoc solution :undoing)
                       moved
                       (assoc :after (:before solution)
                              :resisted true))))))))

(defn- undo-outside-history
  "Takes back, once the history is where it was, what the solution of
  `visit` did outside it."
  [visit]
  (ptk/reify ::undo-outside-history
    ptk/WatchEvent
    (watch [_ state stream]
      (when (visiting? state visit)
        (let [tour                   (:tour state)
              {:keys [before world]} (:solution tour)
              undo                   (:undo (get-step (get-definition state) tour))]
          (if (= before (get-history-mark state))
            (->> (rx/concat
                  (from-events (undo (get-world state) world))
                  (->> (wait-until #(or (not (visiting? % visit))
                                        (and (idle? %) (not (solution-left? %))))
                                   poll-ms
                                   settle-limit-ms)
                       (rx/map (fn [_] (undo-ended visit true)))))
                 (rx/take-until (watch-closing stream)))
            (rx/of (undo-ended visit false))))))))

(defn- undo-to-mark
  [state mark]
  (if (= :start mark)
    (dwu/undo-to-index -1)
    (dwu/undo-to-index (d/index-of-pred (dm/get-in state [:workspace-undo :items])
                                        #(= mark (:history-id %))))))

(def undo-solution
  (ptk/reify ::undo-solution
    ptk/WatchEvent
    (watch [it state stream]
      (let [{:keys [shown solution visit] :as tour} (:tour state)
            {:keys [before after]}                  solution
            params                                  (rt/get-params state)]
        (cond
          (or (not shown)
              (:undoing solution))
          nil

          (:pending solution)
          (->> stream
               (rx/filter (ptk/type? ::solution-settled))
               (rx/take 1)
               (rx/map (constantly it))
               (rx/take-until (watch-leave stream)))

          (editing? state)
          (stop-editing-first it)

          (solution-replaced? state)
          (rx/of (solution-withdrawn))

          :else
          (rx/concat
           (if (some? (:undo (get-step (get-definition state) tour)))
             (rx/of (undo-started)
                    (when (not= before after)
                      (undo-to-mark state before))
                    (undo-outside-history visit))
             (rx/of (when (not= before after)
                      (undo-to-mark state before))
                    (solution-undone)))
           ;; The left sidebar follows the URL. If the URL kept naming the
           ;; panel the solution opened, the reader could not open it again.
           (when (not= (:route-layout solution) (:layout params))
             (rx/of (rt/nav :workspace
                            (d/without-nils
                             (assoc params :layout (:route-layout solution)))
                            ::rt/replace true)))))))))

;; --- PROGRESS

(defn- progress-updated
  [prev tour]
  (ptk/reify ::progress-updated
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :tour tour))

    ptk/WatchEvent
    (watch [_ _ _]
      (when (not= (:complete prev) (:complete tour))
        (rx/of (tour-event "complete-tour-step" tour))))))

(defn- get-watched
  "What the ticks depend on, or nil while no page of the open file is on
  screen: closing a page drops its selection, which is not the reader's
  doing."
  [state]
  (when (and (tour-open? state)
             (or (on-dashboard? state)
                 (some? (:current-page-id state))))
    {:world (get-world state)
     :mark  (get-history-mark state)}))

(defn- same-watched?
  "Whether a second look would tick the same tasks. The ticks themselves do
  not count, or each look would ask for another, and two tabs on one file
  would correct each other for ever."
  [a b]
  (let [world-a  (:world a)
        world-b  (:world b)
        get-tour #(dissoc (:tour %) :places :done :complete :hint :shown)]
    (and (= (:mark a) (:mark b))
         (identical? (:objects world-a) (:objects world-b))
         (identical? (:local world-a) (:local world-b))
         (identical? (:tokens-lib world-a) (:tokens-lib world-b))
         (= (:tokens-status world-a) (:tokens-status world-b))
         (= (:layout world-a) (:layout world-b))
         (= (:modal world-a) (:modal world-b))
         (= (:observed world-a) (:observed world-b))
         (= (:file world-a) (:file world-b))
         (= (:places world-a) (:places world-b))
         (= (get-tour world-a) (get-tour world-b)))))

(def ^:private ref:watched
  (l/derived get-watched st/state same-watched?))

(defn- watch-progress
  []
  (->> (rx/from-atom ref:watched {:emit-current-value? true})
       ;; Look once the events of a burst are over: each of its
       ;; notifications then reads the same state.
       (rx/observe-on :async)
       (rx/map (fn [_] (get-watched @st/state)))
       (rx/filter some?)
       (rx/pipe (rxo/distinct-contiguous same-watched?))
       (rx/map (fn [{:keys [world]}]
                 (let [state @st/state
                       prev  (:tour state)
                       tour  (cond-> (get-progress state world)
                               (solution-replaced? state)
                               (withdraw-solution))]
                   (when (not= prev tour)
                     (progress-updated prev tour)))))
       (rx/filter some?)))

(defn- watch-storage
  [open-id]
  (->> (rx/from-atom dtr/ref:tour {:emit-current-value? true})
       (rx/filter #(and (some? (dtr/get-place % open-id))
                        (not= :finished (:status %))))
       (rx/tap dtr/store-progress)
       (rx/ignore)))

;; --- SCENE

(defn- run-setup
  [setup]
  (ptk/reify ::run-setup
    ptk/WatchEvent
    (watch [_ state _]
      (from-events (setup (get-world state))))))

(defn- scene-settled
  [visit]
  (ptk/reify ::scene-settled
    ptk/WatchEvent
    (watch [_ state _]
      (when (= visit (dm/get-in state [:tour :visit]))
        (rx/of dwu/reinitialize-undo
               ;; For a new profile, an empty page opens with the board
               ;; tool in hand.
               (dwdc/clear-drawing)
               (prepare-step visit))))))

(defn- lay-scene
  "Adds the shapes of the scene of the open place to its empty page. In the
  practice file, it also goes to the first step, unless the tour started at
  the dashboard and the reader comes from there: the state says `:running`
  before the commit leaves, so a second call finds nothing to do. `claim` is
  the claim of the file that this work holds."
  [claim]
  (let [scene (volatile! nil)]
    (ptk/reify ::lay-scene
      ptk/UpdateEvent
      (update [_ state]
        (if (needs-scene? state)
          (let [definition (get-definition state)
                place      (dm/get-in state [:tour :place])
                home       (= :home place)
                restarts   (and home
                                (not= :dashboard (get-step-place (first (:steps definition)))))
                get-shapes (if home
                             (:scene definition)
                             (dm/get-in definition [:places place :scene]))
                shapes     (get-shapes)
                roles      (into {}
                                 (keep (fn [shape]
                                         (when-let [role (:tour/role shape)]
                                           [role (:id shape)])))
                                 shapes)]
            (vreset! scene (mapv #(dissoc % :tour/role) shapes))
            (-> state
                (cond-> restarts
                  (update :tour #(-> (note-dashboard definition (visit-step definition % 0))
                                     (assoc :complete #{}))))
                (assoc-in [:tour :status] :running)
                (update-in [:tour :roles] merge roles)))
          state))

      ptk/WatchEvent
      (watch [it state stream]
        (when-let [shapes @scene]
          (let [{:keys [place places visit]} (:tour state)
                {:keys [file-id page-id]}    (get places place)
                setup                        (when (= :home place)
                                               (:setup (get-definition state)))
                board-ids                    (into [] (comp (filter ctl/any-layout?) (map :id)) shapes)
                changes                      (-> (pcb/empty-changes it page-id)
                                                 (pcb/with-objects (dsh/lookup-page-objects state))
                                                 (pcb/add-objects shapes)
                                                 (pcb/set-save-undo? false))]
            (->> (rx/concat
                  (rx/of (dch/commit-changes changes))
                  (when (seq board-ids)
                    (rx/of (ptk/data-event :layout/update {:ids board-ids :save-undo? false})))
                  (when (some? setup)
                    (rx/of (run-setup setup)))
                  (->> (wait-until settled? poll-ms settle-limit-ms)
                       (rx/map (fn [_] (scene-settled visit))))
                  ;; Until then, a tab that opens the file finds it empty.
                  (until-saved))
                 (rx/take-until (watch-closing stream))
                 (rx/finalize #(dtr/release-file file-id claim)))))))))

;; --- LIFECYCLE

(defn- begin-tour
  "Prepares the open place and enters the step. While another tab lays the
  scene of this file, it waits for the shapes."
  []
  (ptk/reify ::begin-tour
    ptk/WatchEvent
    (watch [it state stream]
      (let [claim (uuid/next)]
        (cond
          (not (needs-scene? state))
          (rx/of (prepare-step (dm/get-in state [:tour :visit])))

          (dtr/claim-file (:current-file-id state) claim)
          (rx/of (lay-scene claim))

          :else
          (->> (wait-until (complement needs-scene?) poll-ms save-limit-ms)
               (rx/map (constantly it))
               (rx/take-until
                (rx/merge (watch-closing stream)
                          (rx/filter (ptk/type? ::resume-tour) stream)))))))))

(defn- suspend-tour
  "Takes the tour off the screen, unless it is one just created for another
  file. The browser storage keeps it for the next visit to its places."
  [open-id]
  (ptk/reify ::suspend-tour
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (some? (dtr/get-place (:tour state) open-id))
        (dissoc :tour)))))

(defn- watch-leaving
  "Suspends the tour when the open place closes. Progress is looked at once a
  burst of events is over, so the last look is still due: it uses the last
  world seen, because the file has left the state by then."
  [open-id stream]
  (->> (watch-leave stream)
       (rx/with-latest-from
         (->> (rx/from-atom ref:watched {:emit-current-value? true})
              (rx/scan (fn [previous watched] (or watched previous)))))
       (rx/take 1)
       (rx/mapcat (fn [[_ watched]]
                    (let [state @st/state
                          prev  (:tour state)
                          tour  (if (and (some? watched)
                                         (some? (dtr/get-place prev open-id)))
                                  (get-progress state (:world watched))
                                  prev)]
                      (rx/of (when (not= prev tour)
                               (progress-updated prev tour))
                             (suspend-tour open-id)))))
       (rx/take-until (rx/filter (ptk/type? ::resume-tour) stream))))

;; Not the closing of the place: what `watch-leaving` ticks then has to
;; reach the storage first.
(def ^:private tour-stopper-types
  #{::suspend-tour
    ::dtr/tour-created
    ::dtr/tour-closed
    ::resume-tour
    ::tour-finished})

(declare resume-tour)

(defn- tour-adopted
  "Takes over `stored`, the same tour as another tab left it. Every stored
  key is taken, so there is nothing to write back. New ticks alone do not
  start a new visit: the reader may be in the middle of the step."
  [stored]
  (let [visit (volatile! nil)]
    (ptk/reify ::tour-adopted
      ptk/UpdateEvent
      (update [_ state]
        (let [current (:tour state)
              tour    (merge current stored)]
          (if (= (:step current) (:step stored))
            (assoc state :tour tour)
            (let [tour (resume-visit (get-definition state) tour)]
              (vreset! visit (:visit tour))
              (assoc state :tour tour)))))

      ptk/WatchEvent
      (watch [_ _ _]
        (when-let [visit @visit]
          (enter-once-settled visit true))))))

(defn- follow-stored-tour
  "Brings the tour of `open-id` in line with what another tab stored."
  [open-id]
  (ptk/reify ::follow-stored-tour
    ptk/WatchEvent
    (watch [_ state _]
      (let [tour   (:tour state)
            stored (dtr/get-stored-tour)]
        (rx/of
         (cond
           (not (dtr/same-tour? tour stored))
           (dtr/tour-closed (dtr/get-home-id tour))

           ;; The other tab gave this place to its own file, and looking for
           ;; a place again would take it back, and so on. Or it went on to a
           ;; step that does not show on the dashboard.
           (nil? (dtr/get-place stored open-id))
           (suspend-tour open-id)

           :else
           (tour-adopted stored)))))))

(defn- place-found
  "Records the open file as the place `key` of the stored `tour`, which runs
  from there."
  [file-id tour key]
  (ptk/reify ::place-found
    ptk/WatchEvent
    (watch [_ state _]
      (dtr/store-progress (assoc-in tour [:places key]
                                    {:team-id (:current-team-id state)
                                     :file-id file-id
                                     :page-id (:current-page-id state)}))
      (rx/of (resume-tour file-id)))))

(defn- find-place
  "Key of the place that the open file plays, once its page is loaded. A
  known disposable place is taken: another file in it would be deleted, and
  the one made for the tour would not. A place that the engine makes is never
  looked for."
  [state places tour]
  (when (some? (dsh/lookup-page state))
    (some (fn [[key {:keys [found? disposable]}]]
            (when (and (some? found?)
                       (not (and disposable (contains? (:places tour) key)))
                       (found? state tour))
              key))
          places)))

(def ^:private search-stopper-types
  #{::dw/finalize-workspace
    ::dtr/tour-created
    ::resume-tour})

(defn- watch-unknown-file
  "Waits for the open file to prove a place of the stored tour. What proves
  it may load well after the file. Nil when no running tour has places to
  look for."
  [file-id stream]
  (let [tour   (dtr/get-stored-tour)
        places (:places (get definitions (:id tour)))]
    (when (and (some? places)
               (some? (:places tour))
               (= :running (:status tour)))
      (->> (rx/merge
            (->> (dtr/watch-stored-tour)
                 (rx/map (fn [_] (resume-tour file-id))))
            (->> (rx/from-atom (l/derived #(find-place % places tour) st/state)
                               {:emit-current-value? true})
                 (rx/filter some?)
                 ;; Let the event that brought the proof finish first.
                 (rx/observe-on :async)
                 (rx/map (fn [_]
                           ;; Another tab may have ended the tour since.
                           (let [stored (dtr/get-stored-tour)]
                             (when (dtr/same-tour? tour stored)
                               (when-let [key (find-place @st/state places stored)]
                                 (place-found file-id stored key))))))
                 (rx/filter some?)
                 (rx/take 1)))
           (rx/take-until
            (rx/filter #(contains? search-stopper-types (ptk/type %)) stream))))))

(defn resume-tour
  "Runs the stored tour that has `open-id`, as `dtr/get-place` takes it, among
  its places. The copy in the state may be old: another tab may have moved
  the tour on, or ended it, while the file or the card was loading. Only a
  finished tour, which the storage has forgotten, stays as the state has it.
  In any other file, waits for the file to prove a place of the stored tour."
  [open-id]
  (ptk/reify ::resume-tour
    ptk/UpdateEvent
    (update [_ state]
      (let [current    (:tour state)
            here       (some? (dtr/get-place current open-id))
            tour       (dtr/get-stored-tour open-id)
            definition (get definitions (:id tour))]
        (cond
          (and here (= :finished (:status current)))
          state

          (nil? definition)
          (cond-> state here (dissoc :tour))

          :else
          (let [place (dtr/get-place tour open-id)
                tour  (cond-> (assoc (resume-visit definition tour) :place place)
                        ;; Here the tour runs before its scene is laid.
                        (= :dashboard place)
                        (assoc :status :running))]
            (assoc state :tour (note-dashboard definition tour))))))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [tour (:tour state)]
        (if (nil? (dtr/get-place tour open-id))
          (when (uuid? open-id)
            (watch-unknown-file open-id stream))
          (rx/merge
           (watch-leaving open-id stream)

           (when (not= :finished (:status tour))
             (->> (rx/merge
                   (->> (wait-until place-ready? 0 nil)
                        (rx/map (fn [_] (begin-tour))))
                   (watch-progress)
                   (watch-storage open-id)
                   (->> (dtr/watch-stored-tour)
                        (rx/map (fn [_] (follow-stored-tour open-id)))))
                  (rx/take-until
                   (rx/filter #(contains? tour-stopper-types (ptk/type %)) stream))))))))))

(def leave-tour
  (ptk/reify ::leave-tour
    ptk/WatchEvent
    (watch [_ state _]
      (when-let [tour (:tour state)]
        (rx/of (when (not= :finished (:status tour))
                 (tour-event "leave-tour" tour))
               (dtr/tour-closed (dtr/get-home-id tour)))))))

(defn- tour-finished
  [file-id]
  (ptk/reify ::tour-finished
    ptk/UpdateEvent
    (update [_ state]
      (update state :tour #(-> (withdraw-solution %)
                               (assoc :status :finished
                                      :hint false))))

    ptk/EffectEvent
    (effect [_ _ _]
      (dtr/clear-stored-tour file-id))))

(def finish-tour
  (ptk/reify ::finish-tour
    ptk/WatchEvent
    (watch [_ state _]
      (let [tour       (:tour state)
            definition (get-definition state)
            enter      (dm/get-in definition [:recap :enter])]
        (when (= :running (:status tour))
          (rx/concat
           ;; The recap follows the last step, so it is laid out where that
           ;; step happens and nowhere else.
           (when (and (some? enter)
                      (in-step-place? definition tour))
             (from-events (enter (get-world state))))
           (rx/of (tour-finished (dtr/get-home-id tour))
                  (tour-event "finish-tour" tour)
                  (dtr/mark-completed (:id tour)))))))))

(defn- forget-files
  [file-ids]
  (ptk/reify ::forget-files
    ptk/UpdateEvent
    (update [_ state]
      (let [forget #(reduce dissoc % file-ids)]
        (-> state
            (d/update-when :files forget)
            (d/update-when :recent-files forget))))))

(defn- get-practice-files
  "Ids of the files made for the tour: its `:home`, and its known places
  that the engine made or that are disposable."
  [definition tour]
  (into #{}
        (comp (filter (fn [[key _]]
                        (or (= :home key)
                            (made-place? definition key)
                            (dm/get-in definition [:places key :disposable]))))
              (map (fn [[_ place]] (:file-id place))))
        (:places tour)))

(defn- delete-listed-files
  "Moves `file-ids` to the trash while the dashboard lists them, so each one
  leaves the list once it is gone."
  [state file-ids]
  (->> (rx/from file-ids)
       (rx/mapcat (fn [file-id]
                    (rx/concat
                     (delete-file file-id (get-project-id state file-id))
                     (rx/of (forget-files #{file-id})))))))

(defn delete-practice-file
  "Moves the files made for the tour to the trash, then goes back to the
  dashboard, or stays there."
  []
  (ptk/reify ::delete-practice-file
    ptk/WatchEvent
    (watch [_ state stream]
      (when-let [tour (:tour state)]
        (let [file-ids (get-practice-files (get-definition state) tour)
              open-id  (:current-file-id state)]
          (rx/concat
           (rx/of leave-tour)
           ;; A save that reaches a deleted file fails.
           (dps/force-persist-files-and-wait file-ids save-limit-ms)
           (if (on-dashboard? state)
             (delete-listed-files state file-ids)
             (rx/merge
              ;; The open workspace needs the file until it closes.
              (->> stream
                   (rx/filter (ptk/type? ::dw/finalize-workspace))
                   (rx/take 1)
                   (rx/map (fn [_] (forget-files file-ids))))
              ;; The dashboard lists its files when it opens, so open it once
              ;; the files are gone. Deleting the open file leaves it, so that
              ;; one goes last.
              (rx/concat
               (->> (rx/from (sort-by #(= open-id %) file-ids))
                    (rx/mapcat #(delete-file % (get-project-id state %))))
               (rx/of (dcm/go-to-dashboard-recent :team-id :default)))))))))))

;; --- REFS

(def ref:current-step
  (l/derived
   (fn [state]
     (let [tour       (:tour state)
           definition (get definitions (:id tour))]
       (when (and (some? definition)
                  (tour-open? state))
         (let [step     (get-step definition tour)
               key      (get-step-place step)
               here     (in-step-place? definition tour)
               away     (away? definition tour)
               solution (:solution tour)]
           {:tour-id           (:id tour)
            :index             (:step tour)
            :total             (count (:steps definition))
            :place             (:place tour)
            :step-place        key
            ;; The same control exists in every file, so an anchor would
            ;; point at it in the wrong one, and a solution would act there.
            :step              (cond-> step
                                 (not here)
                                 (dissoc :anchor :solve))
            :away?             away
            :can-travel?       (and away
                                    (or (= :dashboard key)
                                        (contains? (:places tour) key)
                                        (made-place? definition key)
                                        (some? (dm/get-in definition [:places key :open]))))
            :preparing?        (true? (:preparing tour))
            :traveling?        (true? (:traveling tour))
            :done              (:done tour)
            :complete?         (step-complete? step tour)
            :hint              (:hint tour)
            :shown             (:shown tour)
            :can-undo-solution (and (some? solution)
                                    (not (:pending solution))
                                    (not (:undoing solution))
                                    (or (not= :dashboard (:place tour))
                                        (some? (:undo step)))
                                    ;; An undo that stopped half way took
                                    ;; back some of the tasks.
                                    (or (:resisted solution)
                                        (tasks-done? step tour)))
            :status            (:status tour)
            :recap             (when (= :finished (:status tour))
                                 (:recap definition))
            :roles             (:roles tour)
            :files             (count (get-practice-files definition tour))}))))
   st/state
   =))
