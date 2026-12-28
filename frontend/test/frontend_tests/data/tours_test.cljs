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
   [app.main.data.helpers :as dsh]
   [app.main.data.modal :as modal]
   [app.main.data.tours :as dtr]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.tours :as tours]
   [app.main.data.workspace.tours.world :as world]
   [app.main.repo :as rp]
   [app.main.store :as st]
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

(defn- open-practice-file
  "Opens an empty file as the workspace leaves it once it is ready, with the
  tour as `start-tour` leaves it. Returns the id of the file."
  []
  (let [file (cthf/sample-file :file)
        tour {:id       :tiny
              :file-id  (:id file)
              :page-id  (cthf/current-page-id file)
              :status   :pending
              :step     0
              :roles    {}
              :done     #{}
              :complete #{}
              :hint     false
              :shown    false}]
    (reset! entered-with-card [])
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
    (t/is (= {:id :stroke-per-side :file-id file-id :page-id page-id :status :pending :step 0}
             (select-keys (:tour @state) [:id :file-id :page-id :status :step])))
    (t/is (contains? @types :app.main.router/navigate))
    (t/is (= file-id (:file-id (dtr/get-stored-tour file-id))))
    (dtr/clear-stored-tour file-id)))
