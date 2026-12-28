;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.tours-test
  (:require
   [app.common.data :as d]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.files :as cthf]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.dashboard :as dd]
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.tours :as dtr]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.tours :as tours]
   [app.main.data.workspace.tours.world :as world]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.util.storage :as storage]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.composable-tests.interpreter :as ftm]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each ftm/fixture)

;; --- A TOUR FOR THE TESTS

;; Whether each `:enter` of the first step found the card in its world.
(def ^:private entered-with-card (atom []))

(defn- get-card
  []
  (world/get-shape (world/get-world @st/state) :card))

(defn- fade
  [id opacity]
  (dwsh/update-shapes [id] #(assoc % :opacity opacity)))

(def ^:private fade-step
  {:id    :fade
   :tasks [{:id :selected :latch true :done? #(world/selected? % :card)}
           {:id :faded :done? #(= 0.5 (:opacity (world/get-shape % :card)))}]
   :solve (fn [world]
            (let [id (:id (world/get-shape world :card))]
              [(dws/select-shapes (d/ordered-set id))
               (fade id 0.5)]))})

(def ^:private tiny-tour
  {:id    :tiny
   :scene (fn []
            [(cts/setup-shape {:type :rect
                               :name "Card"
                               :x 0 :y 0 :width 100 :height 100
                               :opacity 1
                               :tour/role :card})])
   :steps [{:id    :intro
            :enter (fn [world]
                     (swap! entered-with-card conj (some? (world/get-shape world :card)))
                     nil)}
           fade-step
           {:id :end}]
   :recap {:body  (fn [] "Well done")
           :enter (fn [_] [(dws/select-shapes (d/ordered-set))])}})

;; The observed values each function of the definition received.
(def ^:private observed-by (atom {}))

(defn- set-level
  "Changes a part of the state that only `:observe` reads."
  [level]
  (fn [state] (assoc state ::level level)))

(defn- note-observed
  [k]
  (fn [world]
    (swap! observed-by assoc k (:observed world))
    nil))

(defn- high-level?
  [world]
  (< 4 (get-in world [:observed :level])))

(def ^:private observing-tour
  {:id      :tiny
   :observe (fn [state] {:level (::level state 0)})
   :scene   (:scene tiny-tour)
   :setup   (note-observed :setup)
   :steps   [{:id    :level
              :enter (note-observed :enter)
              :tasks [{:id :live :done? high-level?}
                      {:id :latched :latch true :done? high-level?}]
              :solve (fn [world]
                       ((note-observed :solve) world)
                       [(set-level (+ 4 (get-in world [:observed :level])))])}
             {:id    :dialog
              :tasks [{:id :opened :done? #(world/modal-open? % ::dialog)}]}]
   :recap   {:body  (fn [] "Well done")
             :enter (note-observed :recap)}})

;; Where each `:enter` of the tour with places ran.
(def ^:private entered-places (atom []))

(defn- note-place
  [world]
  (swap! entered-places conj (:place world))
  nil)

(defn- plays?
  "A `:found?` that reads the id of the file from the key `k` of the state."
  [k]
  (fn [state _tour]
    (= (get state k) (:current-file-id state))))

(def ^:private places-tour
  {:id      :tiny
   :observe (:observe observing-tour)
   :scene   (:scene tiny-tour)
   :places  {:library {:found?     (plays? ::library)
                       :disposable true}
             :sample  {:found? (plays? ::sample)
                       :open   (fn [world]
                                 [(fn [state] (assoc state ::opened-from (:place world)))])}
             :outside {:found? (plays? ::outside)}}
   :steps   [{:id    :both
              :enter note-place
              :tasks [{:id :faded :done? #(= 0.5 (:opacity (world/get-shape % :card)))}
                      {:id :raised :place :library :done? high-level?}]
              :solve (fn [world]
                       [(fade (:id (world/get-shape world :card)) 0.5)
                        (ptk/data-event ::travel)])}
             {:id     :library
              :place  :library
              :anchor "#library"
              :enter  note-place
              :tasks  [{:id :never :done? (constantly false)}]
              :solve  (fn [_] [(set-level 9)])}
             {:id    :sample
              :place :sample
              :tasks [{:id :never :done? (constantly false)}]}
             {:id    :outside
              :place :outside
              :tasks [{:id :never :done? (constantly false)}]}
             {:id    :reading
              :place :library}]})

(def ^:private home-team-id (uuid/next))

(def ^:private home-dashboard (dtr/get-dashboard-id home-team-id))

(defn- open-practice-file
  "Opens an empty file as the workspace leaves it once it is ready, with the
  tour as `start-tour` leaves it. Returns the id of the file."
  []
  (let [file (cthf/sample-file :file)
        tour {:id       :tiny
              :places   {:home {:team-id home-team-id
                                :file-id (:id file)
                                :page-id (cthf/current-page-id file)}}
              :place    :home
              :status   :pending
              :step     0
              :roles    {}
              :done     #{}
              :complete #{}
              :hint     false
              :shown    false}]
    (reset! entered-with-card [])
    (dtr/store-tour tour)
    (ftm/install-situation (tm/make-situation file))
    (st/emit! (fn [state]
                (assoc state
                       :tour tour
                       :workspace-ready (:id file)
                       :workspace-layout #{:layers}
                       :workspace-local {:zoom 1
                                         :vbox {:x 0 :y 0 :width 1000 :height 1000}
                                         :selected (d/ordered-set)})))
    (:id file)))

(defn- ^:async wait-entered
  []
  (await (async/wait-for-store st/state
                               #(true? (get-in @st/state [:tour :entered]))
                               "the step is entered")))

(defn- ^:async start-running
  "Starts the tour in a new practice file. Returns the id of the file."
  []
  (let [file-id (open-practice-file)]
    (st/emit! (tours/resume-tour file-id))
    (await (wait-entered))
    file-id))

(defn- close-workspace
  []
  (st/emit! (ptk/data-event ::dw/finalize-workspace)))

(defn- ^:async start-with-places
  "Starts the tour with places in its practice file. Returns the id of the
  file."
  []
  (reset! entered-places [])
  (st/emit! (fn [state]
              (-> state
                  (assoc ::level 0)
                  (dissoc ::library ::sample ::outside ::opened-from))))
  (await (start-running)))

(defn- leave-file
  "What the workspace does to the state when it closes a file."
  []
  (ptk/reify ::dw/finalize-workspace
    ptk/UpdateEvent
    (update [_ state]
      (-> state
          (dissoc :current-file-id
                  :current-page-id
                  :workspace-ready
                  :workspace-local
                  :workspace-undo)
          (update :files update-vals #(dissoc % :data))))))

(defn- open-file
  "Opens `file` as the workspace leaves it once it is loaded."
  [file]
  (st/emit! (fn [state]
              (-> state
                  (assoc-in [:files (:id file)] file)
                  (assoc :current-file-id (:id file)
                         :current-page-id (-> file :data :pages first)
                         :workspace-ready (:id file)
                         :workspace-undo {}
                         :workspace-local {:zoom 1
                                           :vbox {:x 0 :y 0 :width 1000 :height 1000}
                                           :selected (d/ordered-set)})))
            (tours/resume-tour (:id file))))

(defn- switch-file
  [file]
  (st/emit! (leave-file))
  (open-file file))

(defn- get-file
  [file-id]
  (get-in @st/state [:files file-id]))

(defn- mark-file
  "Makes `file-id` the file that the place read from the key `k` asks for."
  [k file-id]
  (fn [state] (assoc state k file-id)))

(defn- get-history
  []
  (get-in @st/state [:workspace-undo :items]))

;; --- WORLD

(t/deftest world-helpers-are-total
  (let [id    (uuid/next)
        world {:roles    {:card id :gone (uuid/next)}
               :objects  {id {:id id}}
               :selected #{id}}]
    (t/is (= {:id id} (world/get-shape world :card)))
    (t/is (nil? (world/get-shape world :gone)))
    (t/is (nil? (world/get-shape world :unknown)))
    (t/is (nil? (world/get-shape {} :card)))

    (t/is (world/modal-open? {:modal ::dialog} ::dialog))
    (t/is (not (world/modal-open? {:modal ::other} ::dialog)))
    (t/is (not (world/modal-open? {} ::dialog)))

    (t/is (world/selected? world :card))
    (t/is (not (world/selected? world :gone)))
    (t/is (not (world/selected? {} :card)))
    (t/is (not (world/selected? (update world :selected conj (uuid/next)) :card))
          "one of several selected shapes is not the selected shape")))

(t/deftest world-carries-the-dialog-and-the-observed-values
  (let [state {::level 3 ::modal/modal {:type ::dialog}}]
    (t/is (= {:modal ::dialog :observed {:level 3}}
             (select-keys (world/get-world state (:observe observing-tour))
                          [:modal :observed])))
    (t/is (nil? (:observed (world/get-world state))))
    (t/is (= {:modal nil :observed nil}
             (select-keys (world/get-world {}) [:modal :observed])))))

(t/deftest the-world-of-the-dashboard-holds-no-file
  (let [file  (cthf/sample-file :file)
        ;; The viewer leaves its file in the state
        state {:tour            {:place  :dashboard
                                 :places {:home {:file-id (:id file)}}}
               :files           {(:id file) file}
               :current-file-id (:id file)
               :current-page-id (cthf/current-page-id file)}]
    (t/is (= {:place   :dashboard
              :places  {:home (:id file)}
              :file    {}
              :objects {}}
             (select-keys (world/get-world state) [:place :places :file :objects])))))

(t/deftest side-widths-follow-the-first-visible-stroke
  (let [none {:top 0 :right 0 :bottom 0 :left 0}]
    (t/is (= none (world/side-widths nil)))
    (t/is (= none (world/side-widths {:strokes []})))
    (t/is (= none (world/side-widths {:strokes [{:stroke-width 3 :hidden true}]})))
    (t/is (= {:top 2 :right 2 :bottom 2 :left 6}
             (world/side-widths {:strokes [{:stroke-width 9 :hidden true}
                                           {:stroke-width 2 :stroke-width-left 6}]}))
          "an unset side has the width of the stroke")))

;; --- TASKS

(t/deftest tasks-tick-live-unless-latched
  (let [id       (uuid/next)
        world    (fn [tour selected opacity]
                   {:tour     tour
                    :roles    {:card id}
                    :objects  {id {:id id :opacity opacity}}
                    :selected selected})
        selected (tours/evaluate-step fade-step (world {} #{id} 1))
        faded    (tours/evaluate-step fade-step (world {} #{} 0.5))
        both     (tours/evaluate-step fade-step (world selected #{} 0.5))
        undone   (tours/evaluate-step fade-step (world both #{} 1))]
    (t/is (= #{:selected} (:done selected)))
    (t/is (empty? (:complete selected)))
    (t/is (empty? (:complete (tours/evaluate-step fade-step (world faded #{id} 1))))
          "tasks that held one after the other do not complete the step")
    (t/is (= #{:selected :faded} (:done both)) "a latched task keeps its tick")
    (t/is (= #{:fade} (:complete both)))
    (t/is (= #{:selected} (:done undone)) "a live task loses its tick")
    (t/is (= #{:fade} (:complete undone)) "a completed step stays complete")))

;; --- ENGINE

(t/deftest ^:async scene-is-laid-once-outside-the-history
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny tiny-tour}}
     (let [file-id (open-practice-file)]
       (st/emit! (tours/resume-tour file-id))
       (st/emit! (tours/resume-tour file-id))
       (await (wait-entered))
       (st/emit! (tours/resume-tour file-id))
       (await (wait-entered))

       (let [objects (dsh/lookup-page-objects @st/state)
             tour    (:tour @st/state)]
         (t/is (= 2 (count objects)) "the root and one card")
         (t/is (= "Card" (:name (get-card))))
         (t/is (not (contains? (get-card) :tour/role)))
         (t/is (= :running (:status tour)))
         (t/is (empty? (get-history)))
         (t/is (every? true? @entered-with-card) "a step is entered after its scene is laid")
         (t/is (seq @entered-with-card)))
       (close-workspace)))))

(t/deftest ^:async moving-between-steps-clears-the-step-and-clamps
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny tiny-tour}}
     (await (start-running))
     (let [visit (get-in @st/state [:tour :visit])]
       (st/emit! tours/prev-step)
       (t/is (= visit (get-in @st/state [:tour :visit])) "nothing before the first step"))

     (st/emit! tours/next-step)
     (await (wait-entered))
     (st/emit! tours/toggle-hint
               (dws/select-shapes (d/ordered-set (:id (get-card)))))
     (await (async/wait-for-store st/state
                                  #(= #{:selected} (:done @tours/ref:current-step))
                                  "the selection is ticked"))
     (t/is (= {:index 1 :total 3 :hint true :complete? false}
              (select-keys @tours/ref:current-step [:index :total :hint :complete?])))

     (st/emit! tours/next-step)
     (t/is (= {:index 2 :done #{} :hint false :shown false :complete? true}
              (select-keys @tours/ref:current-step [:index :done :hint :shown :complete?])))
     (await (wait-entered))

     (let [visit (get-in @st/state [:tour :visit])]
       (st/emit! tours/next-step)
       (t/is (= visit (get-in @st/state [:tour :visit])) "nothing after the last step"))

     (st/emit! tours/prev-step)
     (t/is (= {:index 1 :hint false}
              (select-keys @tours/ref:current-step [:index :hint])))
     (close-workspace))))

(t/deftest ^:async undoing-the-solution-gives-the-step-back
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny tiny-tour}}
     (await (start-running))
     (st/emit! tours/next-step)
     (await (wait-entered))

     (st/emit! tours/show-solution)
     (await (async/wait-for-store st/state
                                  #(:can-undo-solution @tours/ref:current-step)
                                  "the solution can be undone"))
     (t/is (= 0.5 (:opacity (get-card))))
     (t/is (= 1 (count (get-history))) "the solution is one undo entry")
     (t/is (true? (:complete? @tours/ref:current-step)))

     (st/emit! tours/undo-solution)
     (await (async/wait-for-store st/state
                                  #(false? (:shown @tours/ref:current-step))
                                  "the solution is undone"))
     (t/is (= 1 (:opacity (get-card))))
     (t/is (empty? (get-in @st/state [:workspace-local :selected])))
     (await (async/settle))
     (t/is (= {:done #{} :complete? false :can-undo-solution false}
              (select-keys @tours/ref:current-step [:done :complete? :can-undo-solution])))
     (close-workspace))))

(t/deftest ^:async undoing-the-solution-never-undoes-a-later-edit
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny tiny-tour}}
     (await (start-running))
     (st/emit! tours/next-step)
     (await (wait-entered))
     (st/emit! tours/show-solution)
     (await (async/wait-for-store st/state
                                  #(:can-undo-solution @tours/ref:current-step)
                                  "the solution can be undone"))

     ;; Emitted together: the offer is checked again when it is taken.
     (st/emit! (fade (:id (get-card)) 0.7)
               tours/undo-solution)
     (t/is (= 0.7 (:opacity (get-card))))
     (t/is (= 2 (count (get-history))))
     (t/is (false? (:shown @tours/ref:current-step)))
     (close-workspace))))

(defn- ^:async wait-done
  [done msg]
  (await (async/wait-for-store st/state
                               #(= done (:done @tours/ref:current-step))
                               msg)))

(t/deftest ^:async an-observed-value-ticks-and-unticks
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny observing-tour}}
     (st/emit! (set-level 1))
     (await (start-running))
     (t/is (= #{} (:done @tours/ref:current-step)))

     (st/emit! (set-level 5))
     (await (wait-done #{:live :latched} "the observed value ticks the tasks"))

     (st/emit! (set-level 1))
     (await (wait-done #{:latched} "only the latched task keeps its tick"))
     (close-workspace))))

(t/deftest ^:async an-open-dialog-ticks
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny observing-tour}}
     (await (start-running))
     (st/emit! tours/next-step)
     (await (wait-entered))
     (st/emit! (modal/show ::other {}))
     (await (async/settle))
     (t/is (= #{} (:done @tours/ref:current-step)) "another dialog does not count")

     (st/emit! (modal/show ::dialog {}))
     (await (wait-done #{:opened} "the open dialog ticks the task"))

     (st/emit! (modal/hide))
     (await (wait-done #{} "closing the dialog unticks the task"))
     (close-workspace))))

(t/deftest ^:async the-functions-of-a-definition-receive-the-observed-values
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny observing-tour}
      rp/cmd!           (mock/stub (fn [_ _] (rx/empty)))}
     (reset! observed-by {})
     (st/emit! (set-level 1))
     (await (start-running))
     (st/emit! tours/show-solution)
     (await (async/wait-for-store st/state
                                  #(:can-undo-solution @tours/ref:current-step)
                                  "the solution holds"))
     (st/emit! tours/finish-tour)
     (t/is (= {:setup {:level 1}
               :enter {:level 1}
               :solve {:level 1}
               :recap {:level 5}}
              @observed-by))
     (close-workspace))))

(t/deftest ^:async a-tour-resumes-from-the-browser-storage
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny tiny-tour}}
     (let [file-id (await (start-running))
           card-id (:id (get-card))]
       (st/emit! tours/next-step)
       (await (wait-entered))
       (st/emit! tours/toggle-hint)

       (close-workspace)
       (t/is (nil? (:tour @st/state)) "closing the file takes the tour off the screen")

       (st/emit! (tours/resume-tour file-id))
       (await (wait-entered))
       (t/is (= {:tour-id :tiny :index 1 :status :running :hint true :roles {:card card-id}}
                (select-keys @tours/ref:current-step [:tour-id :index :status :hint :roles])))
       (t/is (= 2 (count (dsh/lookup-page-objects @st/state))) "the scene is not laid again")

       (st/emit! tours/leave-tour)
       (t/is (nil? (:tour @st/state)))
       (t/is (nil? (dtr/get-stored-tour file-id)))
       (close-workspace)))))

(t/deftest ^:async finishing-shows-the-recap-and-records-the-tour
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny tiny-tour}
      rp/cmd!           (mock/stub (fn [_ _] (rx/empty)))}
     (let [file-id (await (start-running))]
       (st/emit! (tours/go-to-step 2))
       (await (wait-entered))
       (st/emit! (dws/select-shapes (d/ordered-set (:id (get-card)))))
       (t/is (nil? (:recap @tours/ref:current-step)))

       (st/emit! tours/finish-tour)
       (let [{:keys [status recap index]} @tours/ref:current-step]
         (t/is (= :finished status))
         (t/is (= 2 index))
         (t/is (= "Well done" ((:body recap)))))
       (t/is (empty? (get-in @st/state [:workspace-local :selected])) "the recap prepared the workspace")
       (t/is (dtr/completed? (:profile @st/state) :tiny))
       (t/is (nil? (dtr/get-stored-tour file-id)) "a reload does not start it again")
       (close-workspace)))))

;; --- PLACES

(t/deftest ^:async a-tour-resumes-in-a-known-place
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (let [home-id (await (start-with-places))
           roles   {:card (:id (get-card))}
           library (cthf/sample-file :library)]
       (st/emit! (mark-file ::library (:id library)))
       (switch-file library)
       (await (wait-entered))

       ;; Once recorded, the place needs no proof.
       (st/emit! (mark-file ::library nil))
       (switch-file library)
       (await (wait-entered))
       (t/is (= :library (get-in @st/state [:tour :place])))
       (t/is (= {:file-id (:id library)
                 :page-id (cthf/current-page-id library)}
                (select-keys (get-in @st/state [:tour :places :library]) [:file-id :page-id])))
       (t/is (= {:tour-id :tiny :index 0 :status :running :roles roles :files 2}
                (select-keys @tours/ref:current-step [:tour-id :index :status :roles :files])))
       (t/is (= 1 (count (dsh/lookup-page-objects @st/state))) "the scene is laid only at home")

       (st/emit! tours/leave-tour)
       (t/is (nil? (:tour @st/state)))
       (t/is (nil? (dtr/get-stored-tour home-id)) "the tour can be left from any place")
       (close-workspace)))))

(t/deftest ^:async a-place-is-found-after-its-file-opened
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (await (start-with-places))
     (let [library (cthf/sample-file :library)]
       (switch-file library)
       (await (async/settle))
       (t/is (nil? @tours/ref:current-step))

       (st/emit! (mark-file ::library (:id library)))
       (await (wait-entered))
       (t/is (= :library (get-in @st/state [:tour :place])))
       (t/is (= :tiny (:id (dtr/get-stored-tour (:id library)))))

       (st/emit! tours/leave-tour)
       (close-workspace)))))

(t/deftest ^:async a-later-file-replaces-only-a-place-that-is-not-disposable
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (let [home-id (await (start-with-places))
           library (cthf/sample-file :library)
           outside (cthf/sample-file :outside)
           later   (cthf/sample-file :later)
           get-id  #(get-in (dtr/get-stored-tour home-id) [:places % :file-id])]
       (st/emit! (mark-file ::library (:id library))
                 (mark-file ::outside (:id outside)))
       (switch-file library)
       (await (wait-entered))
       (switch-file outside)
       (await (wait-entered))

       (st/emit! (mark-file ::library (:id later)))
       (switch-file later)
       (await (async/settle))
       (await (async/settle))
       (t/is (nil? (:tour @st/state)))
       (t/is (= (:id library) (get-id :library)))

       (st/emit! (mark-file ::outside (:id later)))
       (await (wait-entered))
       (t/is (= (:id later) (get-id :outside)))
       (t/is (= (:id library) (get-id :library)))

       (st/emit! tours/leave-tour)
       (close-workspace)))))

(t/deftest ^:async an-unrelated-file-shows-no-tour
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (let [home-id (await (start-with-places))
           stored  (dtr/get-stored-tour home-id)]
       (switch-file (cthf/sample-file :other))
       (st/emit! (set-level 5))
       (await (async/settle))
       (t/is (nil? (:tour @st/state)))
       (t/is (nil? @tours/ref:current-step))
       (t/is (= stored (dtr/get-stored-tour home-id)))

       (st/emit! (leave-file))
       (dtr/clear-stored-tour home-id)))))

(t/deftest ^:async a-task-asked-in-another-place-completes-a-step-of-home
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (let [home-id (await (start-with-places))
           page-id (:current-page-id @st/state)
           card-id (:id (get-card))
           ;; The same shapes with other values, as in a copy of the file.
           library (-> (get-file home-id)
                       (assoc :id (uuid/next)))]
       (st/emit! (set-level 5)
                 (fade card-id 0.5))
       (await (wait-done #{:faded} "a task of the other place is not asked at home"))
       (t/is (false? (:complete? @tours/ref:current-step)))

       (st/emit! (set-level 0)
                 (mark-file ::library (:id library)))
       (switch-file library)
       (await (wait-entered))
       (await (async/settle))
       (t/is (= 1 (get-in (dsh/lookup-page-objects @st/state (:id library) page-id)
                          [card-id :opacity])))
       (t/is (= #{:faded} (:done @tours/ref:current-step)) "the tick of home survives")
       (t/is (false? (:away? @tours/ref:current-step)) "a task is still open here")

       (st/emit! (set-level 5))
       (await (wait-done #{:faded :raised} "the task ticks in its place"))
       (t/is (true? (:complete? @tours/ref:current-step)))
       (t/is (false? (:away? @tours/ref:current-step)) "a complete step asks for no travel")

       (st/emit! tours/leave-tour)
       (close-workspace)))))

(t/deftest ^:async leaving-a-file-stores-the-last-progress
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (let [home-id (await (start-with-places))]
       ;; Emitted together: the file closes before the task is looked at.
       (st/emit! (fade (:id (get-card)) 0.5)
                 (leave-file))
       (t/is (nil? (:tour @st/state)))
       (t/is (= #{:faded} (:done (dtr/get-stored-tour home-id))))
       (dtr/clear-stored-tour home-id)))))

(t/deftest ^:async leaving-a-file-keeps-the-tour-created-for-another
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (let [home-id (await (start-with-places))
           created {:id     :tiny
                    :places {:home {:file-id (uuid/next) :page-id (uuid/next)}}
                    :place  :home
                    :status :pending
                    :step   0}]
       (st/emit! (fn [state] (assoc state :tour created))
                 (leave-file))
       (t/is (= created (:tour @st/state)))
       (st/emit! (fn [state] (dissoc state :tour)))
       (dtr/clear-stored-tour home-id)))))

(t/deftest ^:async a-step-is-entered-and-solved-only-in-its-place
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (await (start-with-places))
     (let [library (cthf/sample-file :library)]
       (t/is (= [:home] @entered-places))
       (st/emit! tours/next-step)
       (await (wait-entered))
       (t/is (= [:home] @entered-places) "the step of the library is not entered at home")
       (t/is (= {:away? true :can-travel? false}
                (select-keys @tours/ref:current-step [:away? :can-travel?])))
       (t/is (not-any? #(contains? (:step @tours/ref:current-step) %) [:anchor :solve]))

       (st/emit! tours/show-solution)
       (t/is (= 0 (::level @st/state)))
       (t/is (false? (:shown @tours/ref:current-step)))

       (st/emit! (mark-file ::library (:id library)))
       (switch-file library)
       (await (wait-entered))
       (t/is (= [:home :library] @entered-places) "the step is entered on arrival")
       (t/is (= {:away? false :can-travel? false}
                (select-keys @tours/ref:current-step [:away? :can-travel?])))
       (t/is (= "#library" (get-in @tours/ref:current-step [:step :anchor])))

       (st/emit! tours/leave-tour)
       (close-workspace)))))

(t/deftest ^:async a-step-is-away-once-nothing-is-left-to-do-in-the-open-place
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (await (start-with-places))
     (let [library (cthf/sample-file :library)]
       (t/is (false? (:away? @tours/ref:current-step)) "never away in its own place")
       (st/emit! (tours/go-to-step 4))
       (t/is (true? (:away? @tours/ref:current-step)) "a step without tasks")

       (st/emit! (tours/go-to-step 0)
                 (mark-file ::library (:id library)))
       (switch-file library)
       (await (wait-entered))
       (t/is (false? (:away? @tours/ref:current-step)) "its open task is asked here")

       (st/emit! (set-level 5))
       (await (wait-done #{:raised} "the task asked here is done"))
       (t/is (= {:away? true :can-travel? true :complete? false}
                (select-keys @tours/ref:current-step [:away? :can-travel? :complete?])))

       (st/emit! (tours/go-to-step 4))
       (t/is (false? (:away? @tours/ref:current-step)))

       (st/emit! tours/leave-tour)
       (close-workspace)))))

(t/deftest ^:async a-solution-answers-only-for-the-open-place
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (await (start-with-places))
     (st/emit! tours/show-solution)
     (await (async/wait-for-store st/state
                                  #(nil? (get-in @st/state [:tour :solution :pending]))
                                  "the solution is settled"))
     (t/is (= {:done #{:faded} :complete? false :shown true :can-undo-solution true}
              (select-keys @tours/ref:current-step [:done :complete? :shown :can-undo-solution])))

     (st/emit! tours/leave-tour)
     (close-workspace))))

(t/deftest ^:async undoing-the-solution-keeps-the-ticks-of-other-places
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (let [home-id (await (start-with-places))
           home    (get-file home-id)
           library (cthf/sample-file :library)]
       (st/emit! (set-level 5)
                 (mark-file ::library (:id library)))
       (switch-file library)
       (await (wait-done #{:raised} "the task of the library is done"))
       (switch-file home)
       (await (wait-entered))

       (st/emit! tours/show-solution)
       (await (async/wait-for-store st/state
                                    #(:can-undo-solution @tours/ref:current-step)
                                    "the solution can be undone"))
       (t/is (= #{:faded :raised} (:done @tours/ref:current-step)))

       (st/emit! tours/undo-solution)
       (await (async/wait-for-store st/state
                                    #(false? (:shown @tours/ref:current-step))
                                    "the solution is undone"))
       (await (async/settle))
       (t/is (= {:done #{:raised} :complete? false}
                (select-keys @tours/ref:current-step [:done :complete?])))

       (st/emit! tours/leave-tour)
       (close-workspace)))))

(t/deftest ^:async the-reader-travels-to-a-known-or-an-openable-place
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (let [home-id (await (start-with-places))
           home    (get-file home-id)
           library (cthf/sample-file :library)
           travel  #(select-keys @tours/ref:current-step [:away? :can-travel?])
           targets (atom [])]
       (st/emit! (mark-file ::library (:id library)))
       (switch-file library)
       (await (wait-entered))
       (switch-file home)
       (await (wait-entered))

       (st/emit! (tours/go-to-step 1))
       (t/is (= {:away? true :can-travel? true} (travel)) "a known place")
       ;; Watched by hand: the navigation needs a browser
       (await (async/observe (->> (ptk/watch tours/go-to-place @st/state nil)
                                  (rx/mapcat #(ptk/watch % @st/state nil)))
                             :on-next #(swap! targets conj (:params @%))))
       (t/is (= [{:file-id (:id library)
                  :page-id (cthf/current-page-id library)}]
                (map #(select-keys % [:file-id :page-id]) @targets)))

       (st/emit! (tours/go-to-step 2))
       (t/is (= {:away? true :can-travel? true} (travel)) "a place that can be opened")
       (t/is (nil? (::opened-from @st/state)) "nothing moves the reader unasked")
       (st/emit! tours/go-to-place)
       (t/is (= :home (::opened-from @st/state)))

       (st/emit! (tours/go-to-step 3))
       (t/is (= {:away? true :can-travel? false} (travel)) "a place out of reach")
       (t/is (nil? (ptk/watch tours/go-to-place @st/state nil)))

       (st/emit! tours/leave-tour)
       (close-workspace)))))

(t/deftest ^:async a-solution-that-leaves-the-file-is-not-offered-back
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny places-tour}}
     (await (start-with-places))
     (let [library (cthf/sample-file :library)
           sub     (->> st/stream
                        (rx/filter (ptk/type? ::travel))
                        (rx/subs! (fn [_] (switch-file library))))]
       (st/emit! (set-level 5)
                 (mark-file ::library (:id library))
                 tours/show-solution)
       (rx/dispose! sub)
       (await (async/wait-for-store st/state
                                    #(true? (:complete? @tours/ref:current-step))
                                    "the step completes on arrival"))
       (t/is (= {:done #{:faded :raised} :shown false :can-undo-solution false}
                (select-keys @tours/ref:current-step [:done :shown :can-undo-solution])))
       (t/is (nil? (get-in @st/state [:tour :solution])))
       ;; Longer than the engine takes to look at the solution again
       (await (js/Promise. (fn [resolve] (js/setTimeout resolve 200))))
       (t/is (= {} (:workspace-undo @st/state)) "no transaction reaches the new file")

       (st/emit! tours/leave-tour)
       (close-workspace)))))

;; --- UNDO OF WORK OUTSIDE THE HISTORY

(defn- ^:async wait-step
  "Waits until `pred` holds for what the card shows."
  [pred msg]
  (await (async/wait-for-store st/state #(pred @tours/ref:current-step) msg)))

(defn- make-fast-timer
  "`rx/timer`, 50 times as fast: the limits of the engine count its polls.
  Call it before the mocks are in place."
  []
  (let [timer rx/timer]
    (mock/stub (fn
                 ([ms] (timer (/ ms 50)))
                 ([ms period] (timer (/ ms 50) (/ period 50)))))))

(defn- set-published
  "Stands for work on the server, which leaves no undo entry."
  [published]
  (fn [state] (assoc state ::published published)))

(defn- set-stuck
  "While `stuck`, the `:undo` of the step takes nothing back."
  [stuck]
  (fn [state] (assoc state ::stuck stuck)))

(def ^:private publish-tour
  {:id      :tiny
   :observe (fn [state]
              {:published (true? (::published state))
               :stuck     (true? (::stuck state))})
   :scene   (:scene tiny-tour)
   :steps   [{:id    :publish
              :tasks [{:id :faded :done? #(= 0.5 (:opacity (world/get-shape % :card)))}
                      {:id :published :done? #(get-in % [:observed :published])}]
              :solve (fn [world]
                       [(fade (:id (world/get-shape world :card)) 0.5)
                        (set-published true)])
              :undo  (fn [world before]
                       (when-not (or (get-in before [:observed :published])
                                     (get-in world [:observed :stuck]))
                         [(set-published false)]))}]})

(defn- ^:async start-published
  "Starts the tour that publishes, with the file `published` or not, and asks
  for the solution."
  [published]
  (st/emit! (set-published published)
            (set-stuck false))
  (await (start-running))
  (st/emit! tours/show-solution)
  (await (wait-step :can-undo-solution "the solution can be undone")))

(t/deftest ^:async undoing-the-solution-takes-back-the-work-outside-the-history
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny publish-tour}}
     (await (start-published false))
     (t/is (true? (::published @st/state)))

     (st/emit! tours/undo-solution)
     (await (wait-step #(false? (:shown %)) "the solution is undone"))
     (await (async/settle))
     (t/is (false? (::published @st/state)))
     (t/is (= 1 (:opacity (get-card))) "the history went back too")
     (t/is (= {:done #{} :complete? false :can-undo-solution false}
              (select-keys @tours/ref:current-step [:done :complete? :can-undo-solution])))
     (close-workspace))))

(t/deftest ^:async undoing-the-solution-keeps-the-work-done-before-it
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny publish-tour}}
     (await (start-published true))

     (st/emit! tours/undo-solution)
     (await (wait-step #(false? (:shown %)) "the solution is undone"))
     (await (wait-done #{:published} "the task done by the reader keeps its tick"))
     (t/is (true? (::published @st/state)))
     (t/is (= 1 (:opacity (get-card))))
     (close-workspace))))

(t/deftest ^:async a-refused-undo-stays-on-offer
  (let [fast-timer (make-fast-timer)]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny publish-tour}
        rx/timer          fast-timer}
       (await (start-published false))

       (st/emit! (set-stuck true)
                 tours/undo-solution)
       (t/is (false? (:can-undo-solution @tours/ref:current-step))
             "nothing to press while the undo runs")
       (await (wait-step :can-undo-solution "the undo is offered again"))
       ;; The watcher looks at the moved history after the burst
       (await (async/settle))
       (await (async/settle))
       (t/is (= {:shown true :can-undo-solution true}
                (select-keys @tours/ref:current-step [:shown :can-undo-solution])))
       (t/is (true? (::published @st/state)))
       (t/is (= 1 (:opacity (get-card))) "the history went back")

       (st/emit! (set-stuck false)
                 tours/undo-solution)
       (await (wait-step #(false? (:shown %)) "the second undo gives the step back"))
       (t/is (false? (::published @st/state)))
       (t/is (= 1 (:opacity (get-card))))
       (close-workspace)))))

;; --- NEEDS

;; What the world showed to the functions of the tour with needs.
(def ^:private needs-seen (atom {}))

(defn- note-made
  [key]
  (fn [state] (update state ::made (fnil conj []) key)))

(defn- note-made-later
  "Meets the need `key` a while after its events ran, as a request does."
  [key]
  (ptk/reify ::note-made-later
    ptk/WatchEvent
    (watch [_ _ _]
      (->> (rx/from (js/Promise. (fn [resolve] (js/setTimeout resolve 20))))
           (rx/map (fn [_] (note-made key)))))))

(defn- see-needs
  [key world]
  (swap! needs-seen assoc key {:made (get-in world [:observed :made])
                               :done (get-in world [:tour :done])}))

(defn- made?
  [key]
  (fn [world]
    (boolean (some #{key} (get-in world [:observed :made])))))

(def ^:private needs-tour
  {:id      :tiny
   :observe (fn [state] {:made (::made state [])})
   :scene   (:scene tiny-tour)
   :needs   {:base  {:met? (made? :base)
                     :make (fn [_] [(note-made-later :base)])}
             :top   {:met? (made? :top)
                     :make (fn [world]
                             (see-needs :top world)
                             [(fade (:id (world/get-shape world :card)) 0.5)
                              (note-made :top)])}
             :far   {:place :library
                     :met?  (made? :far)
                     :make  (fn [_] [(note-made :far)])}
             :never {:met? (constantly false)
                     :make (fn [_] [(note-made :never)])}}
   :steps   [{:id :intro}
             {:id    :build
              :needs [:base :top :far]
              :tasks [{:id :ready :done? (constantly true)}]
              :enter (fn [world]
                       (see-needs :enter world)
                       nil)}
             {:id :again :needs [:base :top]}
             {:id :leaving :place :library :needs [:base :far]}
             {:id :blocked :needs [:never]}]})

(defn- ^:async start-with-needs
  []
  (reset! needs-seen {})
  (st/emit! (fn [state] (dissoc state ::made)))
  (await (start-running)))

(defn- ^:async wait-preparing
  []
  (await (wait-step :preparing? "the needs are being made")))

(t/deftest ^:async needs-are-made-in-order-before-the-step-is-entered
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny needs-tour}}
     (await (start-with-needs))
     (t/is (nil? (::made @st/state)) "a step without needs makes none")

     (st/emit! (tours/go-to-step 1))
     (await (wait-preparing))
     (await (wait-entered))
     (t/is (= {:made [:base] :done #{}} (:top @needs-seen))
           "a need waits for the one before, and no task ticks meanwhile")
     (t/is (= [:base :top] (get-in @needs-seen [:enter :made])))
     (t/is (= [:base :top] (::made @st/state)) "the need of another place is left to it")
     (t/is (false? (:preparing? @tours/ref:current-step)))
     (t/is (= 0.5 (:opacity (get-card))))
     (t/is (empty? (get-history)) "the first undo does not take a need back")
     (await (wait-done #{:ready} "the tasks tick once the step is entered"))
     (close-workspace))))

(t/deftest ^:async a-need-already-met-is-not-made-again
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny needs-tour}}
     (await (start-with-needs))
     (st/emit! (note-made :top)
               (note-made :base)
               (fade (:id (get-card)) 0.7)
               (tours/go-to-step 2))
     (await (wait-entered))
     (t/is (= [:top :base] (::made @st/state)))
     (t/is (= 0.7 (:opacity (get-card))))
     (t/is (= 1 (count (get-history))) "the history of the reader stays")
     (close-workspace))))

(t/deftest ^:async needs-are-made-for-a-step-of-another-place
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny needs-tour}}
     (await (start-with-needs))
     (st/emit! (tours/go-to-step 3))
     (await (wait-entered))
     (t/is (= [:base] (::made @st/state)))
     (close-workspace))))

(t/deftest ^:async a-need-out-of-reach-does-not-block-the-step
  (let [fast-timer (make-fast-timer)]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny needs-tour}
        rx/timer          fast-timer}
       (await (start-with-needs))
       (st/emit! (tours/go-to-step 4))
       (await (wait-preparing))
       (await (wait-entered))
       (t/is (= [:never] (::made @st/state)) "it is tried once")
       (t/is (= {:index 4 :preparing? false}
                (select-keys @tours/ref:current-step [:index :preparing?])))
       (close-workspace)))))

(t/deftest ^:async a-new-visit-stops-the-needs
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny needs-tour}}
     (await (start-with-needs))
     (st/emit! (tours/go-to-step 1))
     (await (wait-preparing))
     (st/emit! (tours/go-to-step 0))
     (t/is (false? (:preparing? @tours/ref:current-step)))
     (await (wait-entered))
     ;; Longer than the first need and the look that follows it take
     (await (js/Promise. (fn [resolve] (js/setTimeout resolve 200))))
     (t/is (= [:base] (::made @st/state)) "only the need already under way")
     (t/is (nil? (:enter @needs-seen)))
     (t/is (= 0 (:index @tours/ref:current-step)))
     (close-workspace))))

;; --- PLACES THAT THE ENGINE MAKES

(def ^:private making-tour
  {:id     :tiny
   :scene  (:scene tiny-tour)
   :places {:design {:name  (fn [] "Design")
                     :scene (fn []
                              [(cts/setup-shape {:type :rect
                                                 :name "Slot"
                                                 :x 0 :y 0 :width 50 :height 50
                                                 :tour/role :slot})])}}
   :steps  [{:id :intro}
            {:id :design :place :design}]})

(defn- make-nav
  "`rt/nav` that collects the file ids in `visited`: the real one needs a
  browser."
  [visited]
  (mock/stub (fn [_ params & _]
               (swap! visited conj (:file-id params))
               (ptk/data-event ::gone))))

(defn- get-travel
  []
  (select-keys @tours/ref:current-step [:away? :can-travel? :traveling?]))

(t/deftest ^:async a-place-is-made-once-with-its-scene
  (let [created (atom [])
        visited (atom [])
        answer  (rx/subject)]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny making-tour}
        rt/nav            (make-nav visited)
        rp/cmd!           (mock/stub
                           (fn [cmd params]
                             (case cmd
                               :get-project-files (rx/of [{:id (uuid/next) :name "Design"}])
                               :create-file       (do (swap! created conj params) answer)
                               (rx/empty))))}
       (let [home-id    (await (start-running))
             card-id    (:id (get-card))
             project-id (uuid/next)
             design     (cthf/sample-file :design)
             design-id  (:id design)]
         (st/emit! (fn [state] (assoc-in state [:files home-id :project-id] project-id))
                   (tours/go-to-step 1))
         (await (wait-entered))
         (t/is (= {:away? true :can-travel? true :traveling? false} (get-travel)))
         (t/is (empty? @created) "nothing is made unasked")

         (st/emit! tours/go-to-place
                   tours/go-to-place)
         (t/is (= {:away? true :can-travel? true :traveling? true} (get-travel)))
         (rx/push! answer design)
         (rx/end! answer)
         (t/is (= 1 (count @created)) "a second press creates nothing")
         (t/is (= project-id (:project-id (first @created))) "beside the practice file")
         (t/is (not= "Design" (:name (first @created))) "the name was taken")
         (t/is (= [design-id] @visited))
         (t/is (= design-id (get-in (dtr/get-stored-tour home-id)
                                    [:places :design :file-id])))
         (t/is (false? (:traveling? (get-travel))))

         (let [home (get-file home-id)]
           (switch-file design)
           (await (wait-entered))
           (let [slot-id (get-in @st/state [:tour :roles :slot])
                 laid    (get-file design-id)]
             (t/is (= "Slot" (:name (get (dsh/lookup-page-objects @st/state) slot-id))))
             (t/is (= 2 (count (dsh/lookup-page-objects @st/state))) "the root and one slot")
             (t/is (= {:card card-id :slot slot-id} (get-in @st/state [:tour :roles])))
             (t/is (empty? (get-history)))
             (t/is (= {:index 1 :files 2}
                      (select-keys @tours/ref:current-step [:index :files]))
                   "the step stays, and the file goes with the practice file")

             (switch-file home)
             (await (wait-entered))
             (st/emit! tours/go-to-place)
             (t/is (= 1 (count @created)) "a known place is not made again")
             (t/is (= [design-id design-id] @visited))

             (switch-file laid)
             (await (wait-entered))
             (t/is (= 2 (count (dsh/lookup-page-objects @st/state)))
                   "the scene is not laid again")
             (t/is (= slot-id (get-in @st/state [:tour :roles :slot])))))

         (st/emit! tours/leave-tour)
         (close-workspace))))))

(t/deftest ^:async a-place-that-fails-gives-the-button-back
  (let [design  (cthf/sample-file :design)
        cause   (ex-info "no room" {:type :restriction})
        answers (atom [(rx/throw cause) (rx/of design)])
        errors  (atom [])
        visited (atom [])]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny making-tour}
        st/on-error       (atom #(swap! errors conj %))
        rt/nav            (make-nav visited)
        rp/cmd!           (mock/stub
                           (fn [cmd _]
                             (case cmd
                               :get-project-files (rx/of [])
                               :create-file       (let [answer (first @answers)]
                                                    (swap! answers rest)
                                                    answer)
                               (rx/empty))))}
       (await (start-running))
       (st/emit! (tours/go-to-step 1))
       (await (wait-entered))

       (st/emit! tours/go-to-place)
       (t/is (= [cause] @errors) "the failure is reported")
       (t/is (= {:away? true :can-travel? true :traveling? false} (get-travel)))
       (t/is (empty? @visited))
       (t/is (nil? (get-in @st/state [:tour :places :design])))

       (st/emit! tours/go-to-place)
       (t/is (= [(:id design)] @visited) "the second press works")

       (st/emit! tours/leave-tour)
       (close-workspace)))))

;; --- DASHBOARD

(def ^:private dashboard-tour
  {:id      :tiny
   :observe (:observe observing-tour)
   :scene   (:scene tiny-tour)
   :steps   [{:id     :open
              :place  :dashboard
              :anchor {:file :home}
              :enter  note-place
              :tasks  [{:id :opened :place :home :done? #(= :home (:place %))}]}
             {:id     :work
              :enter  note-place
              :tasks  [{:id :faded :done? #(= 0.5 (:opacity (world/get-shape % :card)))}]}
             {:id     :raise
              :place  :dashboard
              :tasks  [{:id :raised :done? high-level?}]
              :solve  (fn [_] [(set-level 9)])}
             {:id     :raise-again
              :place  :dashboard
              :tasks  [{:id :raised :done? high-level?}]
              :solve  (fn [_] [(set-level 9)])
              :undo   (fn [_ _] [(set-level 0)])}]})

(defn- ^:async start-on-dashboard
  "Starts the tour on the dashboard, as `start-tour` leaves it. Returns the
  practice file, which is still empty."
  []
  (let [file (cthf/sample-file :file)
        tour {:id           :tiny
              :places       {:home {:team-id home-team-id
                                    :file-id (:id file)
                                    :page-id (cthf/current-page-id file)}}
              :place        :home
              :status       :pending
              :step         0
              :roles        {}
              :done         #{}
              :complete     #{}
              :hint         false
              :shown        false
              :on-dashboard true}]
    (reset! entered-places [])
    (ftm/install-situation (tm/make-situation file))
    (st/emit! (leave-file))
    (dtr/store-tour tour)
    (st/emit! (fn [state] (assoc state :tour tour ::level 0))
              (tours/resume-tour home-dashboard))
    (await (wait-entered))
    file))

(defn- close-dashboard
  []
  (st/emit! (dd/finalize (uuid/next))))

(t/deftest ^:async a-tour-starts-on-the-dashboard
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny dashboard-tour}}
     (let [file      (await (start-on-dashboard))
           suspended (atom 0)
           sub       (->> st/stream
                          (rx/filter (ptk/type? ::tours/suspend-tour))
                          (rx/subs! (fn [_] (swap! suspended inc))))]
       (t/is (= [:dashboard] @entered-places))
       (t/is (= {:index 0 :status :running :done #{} :away? false}
                (select-keys @tours/ref:current-step [:index :status :done :away?])))
       (t/is (= {:file :home} (get-in @tours/ref:current-step [:step :anchor])))
       (t/is (empty? (get-in @st/state [:tour :roles])) "the scene waits for the file")

       (close-dashboard)
       (close-dashboard)
       (t/is (= 1 @suspended))
       (rx/dispose! sub)
       (t/is (nil? (:tour @st/state)))

       (open-file file)
       (await (wait-done #{:opened} "the task ticks on arrival"))
       (t/is (= {:index 0 :complete? true :away? false}
                (select-keys @tours/ref:current-step [:index :complete? :away?])))
       (t/is (= "Card" (:name (get-card))) "the scene is laid on arrival")
       (t/is (empty? (get-history)))

       (t/is (some? (dtr/get-stored-tour home-dashboard)))
       (st/emit! tours/next-step)
       (t/is (nil? (dtr/get-stored-tour home-dashboard))
             "the reader is not followed to the dashboard")

       (st/emit! tours/leave-tour)
       (close-workspace)))))

(t/deftest ^:async a-step-ticks-and-resumes-on-the-dashboard
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny dashboard-tour}}
     (await (start-on-dashboard))
     (st/emit! (tours/go-to-step 2))
     (await (wait-entered))
     (t/is (= #{} (:done @tours/ref:current-step)))
     (st/emit! (set-level 5))
     (await (wait-done #{:raised} "the task ticks without a file"))
     (t/is (true? (:complete? @tours/ref:current-step)))

     (close-dashboard)
     (t/is (nil? (:tour @st/state)))
     ;; As after a reload
     (st/emit! (tours/resume-tour home-dashboard))
     (await (wait-entered))
     (t/is (= {:index 2 :done #{:raised} :complete? true :away? false}
              (select-keys @tours/ref:current-step [:index :done :complete? :away?])))
     (st/emit! (set-level 1))
     (await (wait-done #{} "the resumed step still looks at the state"))

     (st/emit! tours/leave-tour)
     (close-dashboard))))

(t/deftest ^:async a-half-done-tour-stays-away-from-the-dashboard
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny tiny-tour}}
     (let [home-id (await (start-running))]
       (st/emit! (leave-file)
                 (tours/resume-tour home-dashboard))
       (await (async/settle))
       (t/is (nil? (:tour @st/state)))
       (t/is (nil? @tours/ref:current-step))
       (t/is (some? (dtr/get-stored-tour home-id)) "it waits in its file")
       (dtr/clear-stored-tour home-id))))
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny dashboard-tour}}
     (let [file (await (start-on-dashboard))]
       (close-dashboard)
       (open-file file)
       (await (wait-entered))
       (st/emit! (tours/go-to-step 1))
       (await (wait-entered))
       (st/emit! (leave-file)
                 (tours/resume-tour home-dashboard))
       (await (async/settle))
       (t/is (nil? (:tour @st/state)) "nor at a step that happens in a file")
       (t/is (= 1 (:step (dtr/get-stored-tour (:id file)))))
       (dtr/clear-stored-tour (:id file))))))

(t/deftest ^:async a-step-reached-on-the-dashboard-goes-on-in-its-file
  (let [visited (atom [])]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny dashboard-tour}
        rt/nav            (make-nav visited)}
       (let [file (await (start-on-dashboard))]
         (st/emit! tours/next-step)
         (await (wait-entered))
         (t/is (= {:away? true :can-travel? true :traveling? false} (get-travel)))
         (t/is (some? (dtr/get-stored-tour home-dashboard)) "a reload finds it")
         (st/emit! tours/go-to-place)
         (t/is (= [(:id file)] @visited))

         (close-dashboard)
         (open-file file)
         (await (wait-entered))
         (t/is (= 1 (:index @tours/ref:current-step)) "laying the scene keeps the step")
         (t/is (= "Card" (:name (get-card))))
         (t/is (= [:dashboard :home] @entered-places))
         (t/is (nil? (dtr/get-stored-tour home-dashboard)))

         (st/emit! tours/leave-tour)
         (close-workspace))))))

(t/deftest ^:async a-file-offers-the-way-to-the-drafts
  (let [visited    (atom [])
        project-id (uuid/next)]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny dashboard-tour}
        rt/nav            (mock/stub (fn [route params & _]
                                       (swap! visited conj [route (:project-id params)])
                                       (ptk/data-event ::gone)))}
       (let [file (await (start-on-dashboard))]
         (st/emit! (fn [state]
                     (assoc-in state [:profile :default-project-id] project-id)))
         (close-dashboard)
         (open-file file)
         (await (wait-entered))
         (st/emit! (tours/go-to-step 2))
         (t/is (= {:away? true :can-travel? true :traveling? false} (get-travel)))
         (t/is (= :dashboard (:step-place @tours/ref:current-step)))
         (st/emit! tours/go-to-place)
         (t/is (= [[:dashboard-files project-id]] @visited))

         (st/emit! tours/leave-tour)
         (close-workspace))))))

(t/deftest ^:async a-solution-on-the-dashboard-leaves-no-history
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny dashboard-tour}}
     (await (start-on-dashboard))
     (st/emit! (tours/go-to-step 2))
     (await (wait-entered))
     (st/emit! tours/show-solution)
     (await (async/wait-for-store st/state
                                  #(nil? (get-in @st/state [:tour :solution :pending]))
                                  "the solution is settled"))
     (t/is (= {:shown true :can-undo-solution false}
              (select-keys @tours/ref:current-step [:shown :can-undo-solution])))
     (t/is (nil? (:workspace-undo @st/state)))

     (st/emit! (set-level 0)
               (tours/go-to-step 3))
     (await (wait-entered))
     (st/emit! tours/show-solution)
     (await (async/wait-for-store st/state
                                  #(:can-undo-solution @tours/ref:current-step)
                                  "a step with `:undo` can be undone"))
     (st/emit! tours/undo-solution)
     (await (async/wait-for-store st/state
                                  #(false? (:shown @tours/ref:current-step))
                                  "the solution is undone"))
     (t/is (= 0 (::level @st/state)))
     (t/is (nil? (:workspace-local @st/state)) "no trace of a workspace")

     (st/emit! tours/leave-tour)
     (close-dashboard))))

(t/deftest ^:async another-tab-takes-the-tour-off-the-dashboard
  (let [changes (rx/subject)]
    (await
     (mock/with-mocks*
       {tours/definitions     {:tiny dashboard-tour}
        dtr/watch-stored-tour (fn [] changes)}
       (await (start-on-dashboard))
       (let [stored (dtr/get-stored-tour)
             opened (assoc stored :done #{:opened} :complete #{:open})
             moved  (assoc opened :step 1 :done #{} :on-dashboard false)]
         (dtr/store-tour opened)
         (rx/push! changes nil)
         (t/is (true? (:complete? @tours/ref:current-step)) "the arrival in the file ticks here")

         (dtr/store-tour moved)
         (rx/push! changes nil)
         (t/is (nil? (:tour @st/state)))
         (t/is (= moved (dtr/get-stored-tour)) "the tour goes on in the other tab")

         (dtr/clear-stored-tour (dtr/get-home-id stored))
         (close-dashboard))))))

(t/deftest ^:async deleting-from-the-dashboard-stays-there
  (let [deleted (atom [])
        types   (atom #{})]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny dashboard-tour}
        rp/cmd!           (mock/stub
                           (fn [cmd {:keys [id]}]
                             (if (= :delete-file cmd)
                               (do (swap! deleted conj id)
                                   (rx/of nil))
                               (rx/empty))))}
       (let [file (await (start-on-dashboard))]
         (await (async/observe (ptk/watch (tours/delete-practice-file) @st/state (rx/empty))
                               :on-next #(swap! types conj (ptk/type %))))
         (t/is (= [(:id file)] @deleted))
         (t/is (contains? @types ::tours/forget-files))
         (t/is (not (contains? @types :app.main.data.common/go-to-dashboard-recent)))

         (st/emit! tours/leave-tour)
         (close-dashboard))))))

(t/deftest ^:async the-dashboard-of-another-team-shows-no-tour
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny dashboard-tour}}
     (await (start-on-dashboard))
     (let [other (dtr/get-dashboard-id (uuid/next))]
       (close-dashboard)
       ;; The dashboard loads the card only for a tour that it finds here
       (t/is (nil? (dtr/get-stored-tour other)))
       (st/emit! (tours/resume-tour other))
       (t/is (nil? (:tour @st/state)))
       (close-dashboard)

       (st/emit! (tours/resume-tour home-dashboard))
       (await (wait-entered))
       (t/is (= {:index 0 :status :running}
                (select-keys @tours/ref:current-step [:index :status])))

       (st/emit! tours/leave-tour)
       (close-dashboard)))))

(t/deftest ^:async deleting-the-practice-file-by-hand-ends-the-tour
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny dashboard-tour}
      rp/cmd!           (mock/stub (fn [_ _] (rx/empty)))}
     (let [delete-file #(st/emit! (dd/delete-file {:id % :project-id (uuid/next)}))
           file        (await (start-on-dashboard))]
       (st/emit! (dtr/watch-practice-file))
       (delete-file (uuid/next))
       (t/is (some? @tours/ref:current-step) "another file does not count")

       (delete-file (:id file))
       (t/is (nil? (:tour @st/state)))
       (t/is (nil? (dtr/get-stored-tour)) "a reload does not bring it back")
       (close-dashboard))

     ;; The card is not loaded: the state holds no tour
     (let [file (await (start-on-dashboard))]
       (close-dashboard)
       (t/is (some? (dtr/get-stored-tour home-dashboard)))
       (st/emit! (dtr/watch-practice-file)
                 (dd/delete-file {:id (:id file) :project-id (uuid/next)}))
       (t/is (nil? (dtr/get-stored-tour)))
       (close-dashboard)))))

;; --- OTHER TABS

(t/deftest ^:async the-storage-wins-over-an-old-copy-of-the-tour
  (await
   (mock/with-mocks*
     {tours/definitions {:tiny dashboard-tour}}
     (let [file  (await (start-on-dashboard))
           old   (:tour @st/state)
           moved (assoc (dtr/get-stored-tour)
                        :step 2
                        :roles {:card (uuid/next)}
                        :complete #{:open})
           ;; As the state is while the card loads
           resume-old
           (fn [stored]
             (close-dashboard)
             (if (some? stored)
               (dtr/store-tour stored)
               (dtr/clear-stored-tour (:id file)))
             (st/emit! (fn [state] (assoc state :tour old))
                       (tours/resume-tour home-dashboard)))]
       (resume-old moved)
       (await (wait-entered))
       (await (async/settle))
       (t/is (= 2 (:index @tours/ref:current-step)))
       (t/is (= (:roles moved) (get-in @st/state [:tour :roles])))
       (t/is (= moved (dtr/get-stored-tour)) "nothing older is written back")

       (resume-old nil)
       (t/is (nil? (:tour @st/state)) "a tour that ended does not come back")
       (t/is (nil? (dtr/get-stored-tour)))

       (let [other (-> moved
                       (assoc-in [:places :home :file-id] (uuid/next))
                       (assoc :on-dashboard false))]
         (resume-old other)
         (t/is (nil? (:tour @st/state)) "nor one that another tour replaced")
         (t/is (= other (dtr/get-stored-tour)))
         (dtr/clear-stored-tour (dtr/get-home-id other))
         (close-dashboard))

       ;; The storage has already forgotten a finished tour
       (close-dashboard)
       (st/emit! (fn [state] (assoc state :tour (assoc old :status :finished)))
                 (tours/resume-tour home-dashboard))
       (t/is (= :finished (:status @tours/ref:current-step)))
       (st/emit! tours/leave-tour)
       (close-dashboard)))))

;; `dtr/store-tour` and `dtr/clear-stored-tour` stand for what the other tab
;; does to the storage, and the subject for the notice of the browser.

(t/deftest ^:async a-tour-follows-the-changes-of-another-tab
  (let [changes (rx/subject)]
    (await
     (mock/with-mocks*
       {tours/definitions     {:tiny places-tour}
        dtr/watch-stored-tour (fn [] changes)}
       (let [home-id (await (start-with-places))
             visit   (get-in @st/state [:tour :visit])
             placed  (-> (dtr/get-stored-tour home-id)
                         (assoc-in [:places :library] {:file-id (uuid/next)
                                                       :page-id (uuid/next)}))
             ;; Not what this tab sees: it must not correct it
             ticked  (assoc placed :done #{:faded})
             moved   (assoc ticked :step 1 :done #{} :complete #{:both})]
         ;; The look at the step just entered is still due
         (await (async/settle))
         ;; A new place makes this tab look again
         (dtr/store-tour placed)
         (rx/push! changes nil)
         (await (async/settle))
         (await (async/settle))
         (dtr/store-tour ticked)
         (rx/push! changes nil)
         (await (async/settle))
         (await (async/settle))
         (t/is (= #{:faded} (:done @tours/ref:current-step)))
         (t/is (= (:places ticked) (get-in @st/state [:tour :places])))
         (t/is (= visit (get-in @st/state [:tour :visit])) "the reader is not interrupted")
         (t/is (= ticked (dtr/get-stored-tour home-id)) "nothing is written back")

         (dtr/store-tour moved)
         (rx/push! changes nil)
         (await (wait-entered))
         (await (async/settle))
         (t/is (= {:index 1 :done #{} :away? true :can-travel? true}
                  (select-keys @tours/ref:current-step [:index :done :away? :can-travel?])))
         (t/is (= #{:both} (get-in @st/state [:tour :complete])))
         (t/is (= moved (dtr/get-stored-tour home-id)) "nothing is written back")

         (st/emit! tours/leave-tour)
         (close-workspace))))))

(t/deftest ^:async a-tour-ended-in-another-tab-ends-here
  (let [changes (rx/subject)]
    (await
     (mock/with-mocks*
       {tours/definitions     {:tiny places-tour}
        dtr/watch-stored-tour (fn [] changes)}
       (let [home-id (await (start-with-places))
             library (cthf/sample-file :library)]
         (dtr/clear-stored-tour home-id)
         (st/emit! tours/toggle-hint)
         (t/is (nil? (dtr/get-stored-tour)) "progress does not revive the tour")
         (rx/push! changes nil)
         (t/is (nil? (:tour @st/state)))
         (close-workspace)

         ;; The tour ends while this tab looks for a place of it.
         (let [home-id (await (start-with-places))]
           (switch-file library)
           (dtr/clear-stored-tour home-id)
           (st/emit! (mark-file ::library (:id library)))
           (await (async/settle))
           (await (async/settle))
           (t/is (nil? (:tour @st/state)))
           (t/is (nil? (dtr/get-stored-tour)))
           (st/emit! (leave-file))))))))

(t/deftest ^:async a-tour-replaced-in-another-tab-ends-here
  (let [changes (rx/subject)
        other   {:id       :tiny
                 :places   {:home {:file-id (uuid/next) :page-id (uuid/next)}}
                 :status   :pending
                 :step     0
                 :roles    {}
                 :done     #{}
                 :complete #{}
                 :hint     false}]
    (await
     (mock/with-mocks*
       {tours/definitions     {:tiny places-tour}
        dtr/watch-stored-tour (fn [] changes)}
       (await (start-with-places))
       (dtr/store-tour other)
       (rx/push! changes nil)
       (t/is (nil? (:tour @st/state)))
       (t/is (= other (dtr/get-stored-tour)))
       (close-workspace)

       ;; Left before the notice arrives
       (await (start-with-places))
       (dtr/store-tour other)
       (st/emit! tours/leave-tour)
       (t/is (nil? (:tour @st/state)))
       (t/is (= other (dtr/get-stored-tour)))
       (dtr/clear-stored-tour (dtr/get-home-id other))
       (close-workspace)))))

(t/deftest ^:async the-stored-tour-is-read-from-the-browser-every-time
  (let [items   (js/Map.)
        backend #js {:length     0
                     :getItem    (fn [k] (or (.get items k) nil))
                     :setItem    (fn [k v] (.set items k v))
                     :removeItem (fn [k] (.delete items k))}
        ;; The storage of another tab over the same browser storage
        other   (storage/create-storage backend "penpot-user")
        home-id (uuid/next)
        tour    {:id     :tiny
                 :places {:home {:file-id home-id :page-id (uuid/next)}}
                 :done   #{:faded}}]
    (await
     (mock/with-mocks*
       {storage/local-storage backend}
       (binding [storage/*sync* true]
         (swap! other assoc ::dtr/tour tour))
       (t/is (= tour (dtr/get-stored-tour home-id)))

       (binding [storage/*sync* true]
         (swap! other dissoc ::dtr/tour))
       (t/is (nil? (dtr/get-stored-tour home-id)))))))

(t/deftest ^:async deleting-covers-home-and-the-disposable-places
  (let [deleted (atom #{})
        types   (atom #{})]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny places-tour}
        rp/cmd!           (mock/stub
                           (fn [cmd {:keys [id]}]
                             (if (= :delete-file cmd)
                               (do (swap! deleted conj id)
                                   (if (= id (::library @st/state))
                                     (rx/throw (ex-info "gone" {:type :not-found}))
                                     (rx/of nil)))
                               (rx/empty))))}
       (let [home-id (await (start-with-places))
             library (cthf/sample-file :library)
             outside (cthf/sample-file :outside)]
         (st/emit! (mark-file ::library (:id library))
                   (mark-file ::outside (:id outside)))
         (switch-file library)
         (await (wait-entered))
         (switch-file outside)
         (await (wait-entered))

         ;; Watched by hand: going to the dashboard needs a browser
         (await (async/observe (ptk/watch (tours/delete-practice-file) @st/state (rx/empty))
                               :on-next #(swap! types conj (ptk/type %))))
         (t/is (= #{home-id (:id library)} @deleted))
         (t/is (contains? @types :app.main.data.common/go-to-dashboard-recent))

         (st/emit! tours/leave-tour)
         (close-workspace))))))

;; --- CATALOG

(t/deftest ^:async a-tour-needs-its-flag-and-its-features
  (let [state {:features #{"render-wasm/v1"}}]
    (await
     (mock/with-mocks*
       {cf/flags #{:guided-tours}}
       (t/is (true? (dtr/available? state :stroke-per-side)))
       (t/is (false? (dtr/available? {:features #{}} :stroke-per-side)))
       (t/is (false? (dtr/available? state :unknown)))))
    (await
     (mock/with-mocks*
       {cf/flags #{}}
       (t/is (false? (dtr/available? state :stroke-per-side)))))))

(t/deftest ^:async a-tour-is-hidden-without-its-configuration-flags
  (let [get-listed #(mapv :id (dtr/get-listed-tours))
        catalog    [{:id :tiny :requires #{} :flags #{:some-flag}}
                    {:id :needy :requires #{"some/feature"}}]]
    (await
     (mock/with-mocks*
       {tours/definitions {:tiny dashboard-tour}
        dtr/catalog       catalog
        cf/flags          (conj cf/flags :guided-tours :some-flag)}
       (t/is (= [:tiny :needy] (get-listed)))
       (t/is (true? (dtr/available? {} :tiny)))
       (let [file (await (start-on-dashboard))]
         (close-dashboard)

         (await
          (mock/with-mocks*
            {cf/flags (disj cf/flags :some-flag)}
            (t/is (= [:needy] (get-listed)) "a missing feature does not hide a tour")
            (t/is (false? (dtr/available? {} :tiny)))
            (st/emit! (tours/resume-tour home-dashboard))
            (t/is (nil? (:tour @st/state)))
            (open-file file)
            (t/is (nil? (:tour @st/state)))
            (st/emit! (leave-file))))

         ;; With the flag back, the same stored tour runs again
         (st/emit! (tours/resume-tour home-dashboard))
         (t/is (= :tiny (get-in @st/state [:tour :id])))
         (st/emit! tours/leave-tour)
         (close-dashboard))))))

(t/deftest the-catalog-says-where-each-tour-starts
  (t/is (= (set (map :id dtr/catalog)) (set (keys tours/definitions))))
  (doseq [{:keys [id starts-at]} dtr/catalog]
    (let [step (first (get-in tours/definitions [id :steps]))]
      (t/is (= (= :dashboard (:place step))
               (= :dashboard starts-at))
            (name id)))))

(t/deftest ^:async a-tour-that-starts-at-the-dashboard-opens-the-drafts
  (let [file-id    (uuid/next)
        project-id (uuid/next)
        visited    (atom [])
        state      (atom {:profile {:default-team-id    (uuid/next)
                                    :default-project-id project-id}})
        start      (dtr/start-tour {:id :tiny :origin "test"})]
    (await
     (mock/with-mocks*
       {dtr/catalog [{:id :tiny :title (fn [] "Tiny") :starts-at :dashboard}]
        rt/nav      (mock/stub (fn [route params & _]
                                 (swap! visited conj [route (:project-id params)])
                                 (ptk/data-event ::gone)))
        rp/cmd!     (mock/stub (fn [cmd params]
                                 (case cmd
                                   :get-project-files (rx/of [])
                                   :create-file       (rx/of {:id         file-id
                                                              :name       (:name params)
                                                              :project-id project-id
                                                              :data       {:pages [(uuid/next)]}}))))}
       (swap! state #(ptk/update start %))
       (await (async/observe (ptk/watch start @state nil)
                             :on-next (fn [event]
                                        (when (ptk/update? event)
                                          (swap! state #(ptk/update event %))))))
       (t/is (= [[:dashboard-files project-id]] @visited))
       (t/is (= :dashboard
                (dtr/get-place (:tour @state)
                               (dtr/get-dashboard-id
                                (get-in @state [:profile :default-team-id])))))))))

(t/deftest ^:async completing-a-tour-keeps-the-ones-completed-before
  (let [state  {:profile {:props {:completed-tours #{:design-tokens}}}}
        result (atom state)]
    (await (async/observe (ptk/watch (dtr/mark-completed :stroke-per-side) state nil)
                          :on-next #(swap! result (partial ptk/update %))))
    (t/is (= #{:design-tokens :stroke-per-side}
             (get-in @result [:profile :props :completed-tours])))))

(t/deftest ^:async starting-a-tour-creates-one-file-with-a-free-name
  (let [title      ((:title (dtr/get-tour-info :stroke-per-side)))
        file-id    (uuid/next)
        page-id    (uuid/next)
        project-id (uuid/next)
        created    (atom [])
        types      (atom #{})
        state      (atom {:profile {:default-team-id (uuid/next)
                                    :default-project-id project-id}})
        start      (dtr/start-tour {:id :stroke-per-side :origin "test"})
        again      (dtr/start-tour {:id :stroke-per-side :origin "test"})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [cmd params]
                   (case cmd
                     :get-project-files (rx/of [{:id (uuid/next) :name title}])
                     :create-file       (do (swap! created conj params)
                                            (rx/of {:id file-id
                                                    :name (:name params)
                                                    :project-id project-id
                                                    :data {:pages [page-id (uuid/next)]}})))))}
       (swap! state #(ptk/update start %))
       (let [result (ptk/watch start @state nil)]
         (swap! state #(ptk/update again %))
         (t/is (nil? (ptk/watch again @state nil)) "a second click creates nothing")
         (await (async/observe result
                               :on-next (fn [event]
                                          (swap! types conj (ptk/type event))
                                          (when (ptk/update? event)
                                            (swap! state #(ptk/update event %)))
                                          ;; The navigation's effect needs a browser
                                          (when (= ::dtr/tour-created (ptk/type event))
                                            (ptk/effect event @state nil))))))))
    (t/is (= 1 (count @created)))
    (t/is (= project-id (:project-id (first @created))))
    (t/is (not= title (:name (first @created))))
    (t/is (= {:id :stroke-per-side :place :home :status :pending :step 0}
             (select-keys (:tour @state) [:id :place :status :step])))
    (t/is (= {:home {:team-id (get-in @state [:profile :default-team-id])
                     :file-id file-id
                     :page-id page-id}}
             (get-in @state [:tour :places])))
    (t/is (contains? @types :app.main.router/navigate))
    (t/is (= :home (dtr/get-place (dtr/get-stored-tour file-id) file-id)))
    (dtr/clear-stored-tour file-id)))
