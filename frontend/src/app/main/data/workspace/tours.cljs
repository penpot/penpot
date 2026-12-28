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

  Besides the keys the UI reads, the `:tour` map in the state holds:
  - `:visit`: id of the current visit to a step. Deferred work carries it
    and does nothing once the reader has moved on.
  - `:entered`: the `:enter` events of the step ran. Until then the
    workspace still shows the previous step, so nothing is ticked.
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
   [app.main.data.workspace.tours.design-tokens :as design-tokens]
   [app.main.data.workspace.tours.stroke-per-side :as stroke-per-side]
   [app.main.data.workspace.tours.world :as world]
   [app.main.data.workspace.undo :as dwu]
   [app.main.features :as features]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [beicon.v2.operators :as rxo]
   [okulary.core :as l]
   [potok.v2.core :as ptk]))

(def definitions
  {:stroke-per-side stroke-per-side/tour
   :design-tokens   design-tokens/tour})

(def ^:private poll-ms 50)

;; Longest wait for the work an event started. A slow font must not hold
;; the tour, so the wait ends without failing.
(def ^:private settle-limit-ms 3000)

(def ^:private save-limit-ms 10000)

;; --- PURE HELPERS

(defn- get-definition
  [state]
  (get definitions (dm/get-in state [:tour :id])))

(defn- get-world
  "The world as the running tour observes it."
  [state]
  (world/get-world state (:observe (get-definition state))))

(defn- clamp-step
  [definition index]
  (-> index (max 0) (min (dec (count (:steps definition))))))

(defn- get-step
  [definition tour]
  (nth (:steps definition) (:step tour)))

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
      (dissoc :entered :solution)))

(defn- resume-visit
  "`tour` as a reload finds it: at the same step, with its ticks, but with
  no history to undo a solution from."
  [definition tour]
  (-> (visit-step definition tour (:step tour))
      (assoc :done (:done tour)
             :hint (:hint tour))))

(defn evaluate-step
  "The tour of `world` with the tasks of `step` ticked as the world stands.
  A latched task keeps its tick. The step is complete once all of its tasks
  hold at the same time, and stays so."
  [step world]
  (let [tour  (:tour world)
        tasks (:tasks step)
        done  (into #{}
                    (comp (filter (fn [{:keys [id done? latch]}]
                                    (or (and latch (contains? (:done tour) id))
                                        (done? world))))
                          (map :id))
                    tasks)]
    (cond-> (assoc tour :done done)
      (and (seq tasks) (= (count done) (count tasks)))
      (update :complete (fnil conj #{}) (:id step)))))

(defn- tasks-done?
  "True when every task of `step` holds now."
  [step tour]
  (= (count (:done tour)) (count (:tasks step))))

(defn- step-complete?
  [step tour]
  (or (empty? (:tasks step))
      (contains? (:complete tour) (:id step))))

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
         (not= (:after solution) (get-history-mark state)))))

(defn- withdraw-solution
  [tour]
  (-> tour
      (assoc :shown false)
      (dissoc :solution)))

(defn- get-progress
  "The tour of `state` brought up to date with the rest of the state."
  [state]
  (let [tour (:tour state)]
    (if (and (= :running (:status tour))
             (:entered tour))
      (let [step (get-step (get-definition state) tour)]
        (cond-> (evaluate-step step (get-world state))
          (solution-replaced? state)
          (withdraw-solution)))
      tour)))

(defn- needs-scene?
  "True for a new practice file, and for one closed before its scene was
  saved."
  [state]
  (let [{:keys [status file-id page-id]} (:tour state)]
    (or (= :pending status)
        (and (= :running status)
             (<= (count (dsh/lookup-page-objects state file-id page-id)) 1)))))

(defn- workspace-ready?
  "True when the page of the tour is open and can be edited, measured, and
  zoomed."
  [state]
  (let [{:keys [file-id page-id]} (:tour state)]
    (and (= file-id (:current-file-id state))
         (= file-id (:workspace-ready state))
         (= page-id (:current-page-id state))
         (contains? (dsh/lookup-page-objects state) uuid/zero)
         (some? (dm/get-in state [:workspace-local :vbox]))
         (true? (dm/get-in state [:permissions :can-edit]))
         (or (not (features/active-feature? state "render-wasm/v1"))
             (and (wasm.api/initialized?)
                  (not @wasm.api/shapes-loading?))))))

(defn- settled?
  "True when no layout, text, or token work is in flight."
  [state]
  (and (not (wrf/pending?))
       (empty? (dm/get-in state [:workspace-undo :actions]))))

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
             ::ev/origin "workspace:tour"
             :tour (d/name (:id tour))
             :step (:step tour)}))

(defn- stop-editing-first
  "Undo and tokens refuse to work while a shape is in edition mode."
  [event]
  (rx/concat
   (rx/of :interrupt (dwe/clear-edition-mode))
   (->> (rx/timer 100)
        (rx/map (constantly event)))))

;; --- STEPS

(defn- step-entered
  [visit]
  (ptk/reify ::step-entered
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (= visit (dm/get-in state [:tour :visit]))
        (assoc-in [:tour :entered] true)))))

(defn- enter-step
  "Prepares the workspace for the step of `visit`."
  [visit]
  (ptk/reify ::enter-step
    ptk/WatchEvent
    (watch [_ state _]
      (let [tour (:tour state)]
        (when (= visit (:visit tour))
          (let [enter (:enter (get-step (get-definition state) tour))]
            (rx/concat
             (when (some? enter)
               (from-events (enter (get-world state))))
             (->> (rx/of (step-entered visit))
                  (rx/observe-on :async)))))))))

(defn go-to-step
  [n]
  (let [visit (volatile! nil)]
    (ptk/reify ::go-to-step
      ptk/UpdateEvent
      (update [_ state]
        (if (= :running (dm/get-in state [:tour :status]))
          (let [tour (visit-step (get-definition state) (:tour state) n)]
            (vreset! visit (:visit tour))
            (assoc state :tour tour))
          state))

      ptk/WatchEvent
      (watch [_ _ _]
        (when-let [visit @visit]
          ;; A solution of the step left behind may still be landing.
          (->> (wait-until #(and (settled? %)
                                 (nil? (dm/get-in % [:workspace-undo :transaction])))
                           0
                           settle-limit-ms)
               (rx/map (fn [_] (enter-step visit)))))))))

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
                         :complete     (dm/get-in state [:tour :complete])
                         :local        (:workspace-local state)
                         :layout       (:workspace-layout state)
                         :route-layout (:layout (rt/get-params state))}))))

(defn- solution-holds?
  "True when the workspace shows every task of the step done."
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
    (watch [it state _]
      (let [tour  (:tour state)
            visit (:visit tour)
            solve (when (and (= :running (:status tour))
                             (:entered tour)
                             (not (:shown tour)))
                    (:solve (get-step (get-definition state) tour)))]
        (cond
          (nil? solve)
          nil

          (editing? state)
          (stop-editing-first it)

          :else
          (let [undo-id (js/Symbol)]
            ;; The open transaction gathers the late commits too: a token
            ;; is applied only once its value is resolved.
            (rx/concat
             (rx/of (solution-started)
                    (tour-event "show-tour-solution" tour)
                    (dwu/start-undo-transaction undo-id))
             (from-events (solve (get-world state)))
             (->> (wait-until #(or (not= visit (dm/get-in % [:tour :visit]))
                                   (and (settled? %) (solution-holds? %)))
                              poll-ms
                              settle-limit-ms)
                  (rx/mapcat (fn [_]
                               (rx/of (dwu/commit-undo-transaction undo-id)
                                      (solution-settled visit))))))))))))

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

(defn- solution-undone
  "Gives the step back to the reader. When the history refused to move, the
  solution is still there and stays on offer."
  []
  (ptk/reify ::solution-undone
    ptk/UpdateEvent
    (update [_ state]
      (let [{:keys [before complete local layout]} (dm/get-in state [:tour :solution])]
        (if (= before (get-history-mark state))
          (-> state
              (assoc :workspace-local (restore-local state local))
              (assoc :workspace-layout layout)
              (update :tour withdraw-solution)
              ;; The new visit makes the watcher look again.
              (update :tour assoc
                      :done #{}
                      :complete complete
                      :visit (uuid/next)))
          state)))))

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
      (let [{:keys [shown solution]} (:tour state)
            {:keys [before after]}   solution
            params                   (rt/get-params state)]
        (cond
          (not shown)
          nil

          (:pending solution)
          (->> stream
               (rx/filter (ptk/type? ::solution-settled))
               (rx/take 1)
               (rx/map (constantly it)))

          (editing? state)
          (stop-editing-first it)

          (solution-replaced? state)
          (rx/of (solution-withdrawn))

          :else
          (rx/concat
           (when (not= before after)
             (rx/of (undo-to-mark state before)))
           (rx/of (solution-undone))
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
  [state]
  {:world (get-world state)
   :mark  (get-history-mark state)})

(defn- same-watched?
  "Whether a second look would tick the same tasks. The ticks themselves do
  not count, or each look would ask for another."
  [a b]
  (let [world-a  (:world a)
        world-b  (:world b)
        get-tour #(dissoc (:tour %) :done :complete :hint :shown)]
    (and (= (:mark a) (:mark b))
         (identical? (:objects world-a) (:objects world-b))
         (identical? (:local world-a) (:local world-b))
         (identical? (:tokens-lib world-a) (:tokens-lib world-b))
         (= (:tokens-status world-a) (:tokens-status world-b))
         (= (:layout world-a) (:layout world-b))
         (= (:modal world-a) (:modal world-b))
         (= (:observed world-a) (:observed world-b))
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
       (rx/pipe (rxo/distinct-contiguous same-watched?))
       (rx/map (fn [_]
                 (let [state @st/state
                       prev  (:tour state)
                       tour  (get-progress state)]
                   (when (not= prev tour)
                     (progress-updated prev tour)))))
       (rx/filter some?)))

(defn- watch-storage
  [file-id]
  (->> (rx/from-atom dtr/ref:tour {:emit-current-value? true})
       (rx/filter #(and (= file-id (:file-id %))
                        (not= :finished (:status %))))
       (rx/tap dtr/store-tour)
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
               (enter-step visit))))))

(defn- lay-scene
  "Adds the shapes of the scene to the empty page and goes to the first
  step. The state says `:running` before the commit leaves, so a second
  call finds nothing to do."
  []
  (let [scene (volatile! nil)]
    (ptk/reify ::lay-scene
      ptk/UpdateEvent
      (update [_ state]
        (if (needs-scene? state)
          (let [definition (get-definition state)
                shapes     ((:scene definition))
                roles      (into {}
                                 (keep (fn [shape]
                                         (when-let [role (:tour/role shape)]
                                           [role (:id shape)])))
                                 shapes)]
            (vreset! scene (mapv #(dissoc % :tour/role) shapes))
            (assoc state :tour (-> (visit-step definition (:tour state) 0)
                                   (assoc :status :running
                                          :roles roles
                                          :complete #{}))))
          state))

      ptk/WatchEvent
      (watch [it state _]
        (when-let [shapes @scene]
          (let [{:keys [page-id visit]} (:tour state)
                setup                   (:setup (get-definition state))
                board-ids               (into [] (comp (filter ctl/any-layout?) (map :id)) shapes)
                changes                 (-> (pcb/empty-changes it page-id)
                                            (pcb/with-objects (dsh/lookup-page-objects state))
                                            (pcb/add-objects shapes)
                                            (pcb/set-save-undo? false))]
            (rx/concat
             (rx/of (dch/commit-changes changes))
             (when (seq board-ids)
               (rx/of (ptk/data-event :layout/update {:ids board-ids :save-undo? false})))
             (when (some? setup)
               (rx/of (run-setup setup)))
             (->> (wait-until settled? poll-ms settle-limit-ms)
                  (rx/map (fn [_] (scene-settled visit)))))))))))

;; --- LIFECYCLE

(defn- begin-tour
  []
  (ptk/reify ::begin-tour
    ptk/WatchEvent
    (watch [_ state _]
      (if (needs-scene? state)
        (rx/of (lay-scene))
        (rx/of (enter-step (dm/get-in state [:tour :visit])))))))

(defn- suspend-tour
  "Takes the tour off the screen. The browser storage keeps it for the next
  visit to `file-id`."
  [file-id]
  (ptk/reify ::suspend-tour
    ptk/UpdateEvent
    (update [_ state]
      (cond-> state
        (= file-id (dm/get-in state [:tour :file-id]))
        (dissoc :tour)))))

(def ^:private tour-stopper-types
  #{::dw/finalize-workspace
    ::dtr/tour-created
    ::resume-tour
    ::tour-closed
    ::tour-finished})

(defn resume-tour
  "Runs the tour of the practice file `file-id`, from the state after
  `start-tour` or from the browser storage after a reload. Does nothing in
  any other file."
  [file-id]
  (ptk/reify ::resume-tour
    ptk/UpdateEvent
    (update [_ state]
      (let [current    (:tour state)
            tour       (if (= file-id (:file-id current))
                         current
                         (dtr/get-stored-tour file-id))
            definition (get definitions (:id tour))]
        (if (or (nil? definition)
                (= :finished (:status tour)))
          state
          (assoc state :tour (resume-visit definition tour)))))

    ptk/WatchEvent
    (watch [_ state stream]
      (let [tour (:tour state)]
        (when (= file-id (:file-id tour))
          (rx/merge
           (->> stream
                (rx/filter (ptk/type? ::dw/finalize-workspace))
                (rx/take 1)
                (rx/map (fn [_] (suspend-tour file-id)))
                (rx/take-until (rx/filter (ptk/type? ::resume-tour) stream)))

           (when (not= :finished (:status tour))
             (->> (rx/merge
                   (->> (wait-until workspace-ready? 0 nil)
                        (rx/map (fn [_] (begin-tour))))
                   (watch-progress)
                   (watch-storage file-id))
                  (rx/take-until
                   (rx/filter #(contains? tour-stopper-types (ptk/type %)) stream))))))))))

(defn- tour-closed
  [file-id]
  (ptk/reify ::tour-closed
    ptk/UpdateEvent
    (update [_ state]
      (dissoc state :tour))

    ptk/EffectEvent
    (effect [_ _ _]
      (dtr/clear-stored-tour file-id))))

(def leave-tour
  (ptk/reify ::leave-tour
    ptk/WatchEvent
    (watch [_ state _]
      (when-let [tour (:tour state)]
        (rx/of (when (not= :finished (:status tour))
                 (tour-event "leave-tour" tour))
               (tour-closed (:file-id tour)))))))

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
      (let [tour  (:tour state)
            enter (dm/get-in (get-definition state) [:recap :enter])]
        (when (= :running (:status tour))
          (rx/concat
           (when (some? enter)
             (from-events (enter (get-world state))))
           (rx/of (tour-finished (:file-id tour))
                  (tour-event "finish-tour" tour)
                  (dtr/mark-completed (:id tour)))))))))

(defn- forget-file
  [file-id]
  (ptk/reify ::forget-file
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (d/update-when :files dissoc file-id)
          (d/update-when :recent-files dissoc file-id)))))

(defn delete-practice-file
  "Moves the practice file to the trash, then goes back to the dashboard."
  []
  (ptk/reify ::delete-practice-file
    ptk/WatchEvent
    (watch [_ state stream]
      (when-let [file-id (dm/get-in state [:tour :file-id])]
        (let [project-id (or (dm/get-in state [:files file-id :project-id])
                             (dm/get-in state [:profile :default-project-id]))]
          (rx/concat
           (rx/of leave-tour)
           ;; A save that reaches a deleted file fails.
           (dps/force-persist-files-and-wait #{file-id} save-limit-ms)
           (rx/merge
            ;; The open workspace needs the file until it closes.
            (->> stream
                 (rx/filter (ptk/type? ::dw/finalize-workspace))
                 (rx/take 1)
                 (rx/map (fn [_] (forget-file file-id))))
            ;; The dashboard lists its files when it opens, so open it once
            ;; the file is gone.
            (->> (rp/cmd! :delete-file {:id file-id})
                 (rx/mapcat (fn [_]
                              (rx/of (dd/file-deleted project-id)
                                     (dcm/go-to-dashboard-recent :team-id :default))))))))))))

;; --- REFS

(def ref:current-step
  (l/derived
   (fn [state]
     (let [tour       (:tour state)
           definition (get definitions (:id tour))]
       (when (and (some? definition)
                  (= (:file-id tour) (:current-file-id state)))
         (let [step     (get-step definition tour)
               solution (:solution tour)]
           {:tour-id           (:id tour)
            :index             (:step tour)
            :total             (count (:steps definition))
            :step              step
            :done              (:done tour)
            :complete?         (step-complete? step tour)
            :hint              (:hint tour)
            :shown             (:shown tour)
            :can-undo-solution (and (some? solution)
                                    (not (:pending solution))
                                    (tasks-done? step tour))
            :status            (:status tour)
            :recap             (when (= :finished (:status tour))
                                 (:recap definition))
            :roles             (:roles tour)}))))
   st/state
   =))
