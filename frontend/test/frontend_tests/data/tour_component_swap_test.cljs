;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.tour-component-swap-test
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.logic.override-scan :as scan]
   [app.common.logic.variants :as clv]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.uuid :as uuid]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.thumbnails :as dwth]
   [app.main.data.workspace.thumbnails-wasm :as dwth.wasm]
   [app.main.data.workspace.tours.component-swap :as cs]
   [app.main.data.workspace.tours.world :as tw]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [okulary.core :as l]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (cthi/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after  thw/teardown-wasm-mocks!})

(def ^:private card-color "#faf3e7")
(def ^:private other-color "#fbd87f")

(def ^:private cards [:card-1 :card-2 :card-3])

;; --- HELPERS

(defn- get-roles
  [shapes]
  (into {}
        (keep (fn [{:keys [id] :as shape}]
                (when-let [role (:tour/role shape)]
                  [role id])))
        shapes))

(defn- make-plain-fixture
  "The scene as the engine lays it, before the components are made, and the
  `:tour` of the state."
  []
  (let [shapes  ((:scene cs/tour))
        file    (cthf/sample-file :home)
        page-id (cthf/current-page-id file)]
    {:file (reduce (fn [file {:keys [id frame-id parent-id] :as shape}]
                     (update file :data ctpl/update-page page-id
                             #(ctst/add-shape id (dissoc shape :tour/role) % frame-id parent-id nil true)))
                   file
                   shapes)
     :tour {:id     :component-swap
            :place  :home
            :places {:home {:team-id uuid/zero :file-id (:id file) :page-id page-id}}
            :roles  (get-roles shapes)}}))

(defn- make-fixture
  "The scene with its components. Applying the changes validates the file."
  []
  (let [{:keys [file tour]} (make-plain-fixture)]
    {:tour tour
     :file (->> (#'cs/make-component-changes nil
                                             (:data file)
                                             (cthf/current-page-id file)
                                             (:roles tour))
                (cthf/apply-changes file))}))

(defn- make-state
  ([] (make-state (make-fixture)))
  ([{:keys [file tour]}]
   {:current-file-id  (:id file)
    :current-page-id  (get-in tour [:places :home :page-id])
    :files            {(:id file) file}
    :tour             tour
    :workspace-layout #{:sitemap :layers}
    :workspace-local  {:selected (d/ordered-set)
                       :vport {:width 1260 :height 1080}}}))

(defn- get-world
  [state]
  (tw/get-world state (:observe cs/tour)))

(defn- get-step
  [step-id]
  (d/seek #(= step-id (:id %)) (:steps cs/tour)))

(defn- done?
  [state step-id task-id]
  (let [task (d/seek #(= task-id (:id %)) (:tasks (get-step step-id)))]
    ((:done? task) (get-world state))))

(defn- step-done?
  [state step-id]
  (let [world (get-world state)]
    (every? #((:done? %) world) (:tasks (get-step step-id)))))

(defn- met?
  [state need]
  ((get-in cs/tour [:needs need :met?]) (get-world state)))

(defn- get-content
  [state role]
  (#'cs/get-content (get-world state) role))

(defn- update-role
  [{:keys [current-file-id current-page-id] :as state} role f & args]
  (apply update-in state
         [:files current-file-id :data :pages-index current-page-id
          :objects (get-in state [:tour :roles role])]
         f args))

(defn- select
  [state & ids]
  (assoc-in state [:workspace-local :selected] (into (d/ordered-set) ids)))

(defn- swap-shape
  "Swaps `shape` for the component of the main `content-role`, as the list of
  the Design panel does. Applying the changes validates the file."
  [{:keys [current-file-id current-page-id files] :as state} shape content-role]
  (let [file         (get files current-file-id)
        component-id (:component-id (tw/get-shape (get-world state) content-role))
        [_ changes]  (clv/generate-component-swap-in-place (pcb/empty-changes nil current-page-id)
                                                           (ctpl/get-page (:data file) current-page-id)
                                                           files
                                                           (:data file)
                                                           shape
                                                           component-id
                                                           false)]
    (assoc-in state [:files current-file-id] (cthf/apply-changes file changes))))

(defn- swap
  [state role content-role]
  (swap-shape state (get-content state role) content-role))

(defn- make-filled-state
  []
  (-> (make-state)
      (swap :card-1 :photo)
      (swap :card-2 :map)
      (swap :card-3 :hours)))

(defn- set-fill
  [state roles color]
  (reduce #(update-role %1 %2 assoc :fills [{:fill-color color :fill-opacity 1}])
          state
          roles))

;; --- DEFINITION

(t/deftest the-scene-holds-valid-shapes-and-names-different-roles
  (let [shapes ((:scene cs/tour))]
    (doseq [shape shapes]
      (t/is (some? (cts/check-shape (dissoc shape :tour/role)))))
    (t/is (= (count shapes) (count (into #{} (map :id) shapes))))
    (t/is (= #{:kit :phone :card :content :placeholder :photo :map :hours
               :card-1 :card-2 :card-3}
             (set (keys (get-roles shapes)))))))

(t/deftest only-boards-can-be-picked
  ;; Otherwise a click inside a copy selects a drawing and not the content
  (doseq [shape ((:scene cs/tour))
          :when (not= :frame (:type shape))]
    (t/is (true? (:blocked shape)) (:name shape))))

(t/deftest the-components-are-valid-and-their-copies-equal-to-them
  (let [{:keys [file tour]} (make-fixture)
        {:keys [roles]}     tour
        objects             (:objects (cthf/current-page file))
        get-role            #(get objects (get roles %))
        components          (ctkl/components-seq (:data file))]
    (cthf/validate-file! file)
    (t/is (empty? (scan/scan file {})))
    (t/is (empty? (filter (comp seq :touched) (vals objects))))

    (t/is (= (into #{} (map #(:component-id (get-role %))) [:card :placeholder :photo :map :hours])
             (into #{} (map :id) components)))
    (doseq [role cards]
      (let [card (get-role role)]
        (t/is (= (get roles :card) (:shape-ref card)) (str role))
        (t/is (= (get roles :phone) (:parent-id card)) (str role))))

    (t/testing "the list to swap from shows the contents and not the card"
      (let [get-path #(:path (ctkl/get-component (:data file) (:component-id (get-role %))))]
        (t/is (= 1 (count (into #{} (map get-path) [:placeholder :photo :map :hours]))))
        (t/is (not= (get-path :card) (get-path :placeholder)))))))

(t/deftest the-content-is-what-a-double-click-in-a-card-reaches
  (let [state (make-state)
        world (get-world state)]
    (doseq [role cards]
      (t/is (= (:id (get-content state role))
               (peek (vec (:shapes (tw/get-shape world role)))))
            (str role)))))

(t/deftest steps-point-at-shapes-of-the-scene-and-need-what-the-tour-can-make
  (let [steps (:steps cs/tour)
        roles (get-roles ((:scene cs/tour)))]
    (t/is (= (count steps) (count (into #{} (map :id) steps))))
    (doseq [{:keys [id anchor clear needs]} steps]
      (doseq [role (cond-> (vec clear) (:shape anchor) (conj (:shape anchor)))]
        (t/is (contains? roles role) (str id)))
      (t/is (every? #(contains? (:needs cs/tour) %) needs) (str id)))))

;; --- PREDICATES

(t/deftest a-fresh-scene-fulfils-no-task
  (let [state (make-state)]
    (doseq [{step-id :id tasks :tasks} (:steps cs/tour)
            {task-id :id} tasks
            ;; Being in the file is all that this one asks for
            :when (not= :opened task-id)]
      (t/is (false? (done? state step-id task-id)) (str step-id " " task-id)))
    (doseq [need (keys (:needs cs/tour))]
      (t/is (false? (met? state need)) (str need)))))

(t/deftest predicates-and-events-survive-an-empty-world
  (doseq [world [{} (get-world {})]]
    (doseq [{:keys [id tasks solve enter]} (conj (:steps cs/tour)
                                                 (assoc (:recap cs/tour) :id :recap))]
      (doseq [task tasks]
        (t/is (false? ((:done? task) world)) (str id " " (:id task))))
      (doseq [events [solve enter]
              :when (some? events)]
        (let [result (events world)]
          (t/is (or (nil? result) (sequential? result)) (str id)))))
    (doseq [[need {:keys [met? make]}] (:needs cs/tour)]
      (t/is (false? (met? world)) (str need))
      (t/is (empty? (make world)) (str need)))))

(t/deftest the-file-is-open-only-at-home
  (let [state (make-state)]
    (t/is (true? (done? state :open :opened)))
    (t/is (false? (done? (assoc-in state [:tour :place] :dashboard) :open :opened)))))

(t/deftest the-content-and-not-the-card-has-to-be-selected
  (let [state     (make-state)
        content   (:id (get-content state :card-1))
        selected? #(done? (apply select state %) :select :selected)]
    (t/is (true? (selected? [content])))
    (t/is (false? (selected? [(get-in state [:tour :roles :card-1])])) "the whole card")
    (t/is (false? (selected? [(:id (get-content state :card-2))])) "of another card")
    (t/is (false? (selected? [content (:id (get-content state :card-2))])) "two at once")))

(t/deftest the-first-card-has-to-take-the-photo
  (let [state (make-state)
        done? #(done? % :swap :photo)]
    (t/is (true? (done? (swap state :card-1 :photo))))
    (t/is (true? (done? (-> state (swap :card-1 :map) (swap :card-1 :photo)))) "after a detour")
    (t/is (false? (done? (swap state :card-1 :map))) "another content")
    (t/is (false? (done? (swap state :card-2 :photo))) "another card")))

(t/deftest the-other-cards-take-any-content
  (let [state (make-state)]
    (t/is (true? (step-done? (-> state (swap :card-2 :photo) (swap :card-3 :photo)) :fill)))
    (let [state (swap state :card-2 :hours)]
      (t/is (true? (done? state :fill :second)))
      (t/is (false? (done? state :fill :third)) "one is not both"))
    (t/is (false? (done? (-> state (swap :card-2 :map) (swap :card-2 :placeholder)) :fill :second))
          "the placeholder again")))

(t/deftest the-main-card-has-to-look-different
  (let [state    (make-state)
        changed? #(done? % :change :changed)]
    (t/is (true? (changed? (set-fill state [:card] other-color))))
    (t/is (true? (changed? (update-role state :card assoc :r1 40 :r2 40 :r3 40 :r4 40))))
    (t/is (true? (changed? (update-role state :card assoc :r1 0))) "one corner")
    (t/is (true? (changed? (update-role state :card assoc :fills []))) "no fill")
    (t/is (false? (changed? (set-fill state [:card] (str/upper card-color))))
          "the same color in capitals")
    (t/is (false? (changed? (set-fill state cards other-color))) "only the copies")))

(t/deftest the-copies-have-to-follow-with-their-contents
  (let [state     (make-filled-state)
        followed? #(done? % :change :followed)
        all       (into [:card] cards)]
    (t/is (true? (followed? (set-fill state all other-color))))
    (t/is (true? (followed? (reduce #(update-role %1 %2 assoc :r1 40 :r2 40 :r3 40 :r4 40)
                                    state
                                    all)))
          "other corners")
    (t/is (false? (followed? state)) "nothing changed")
    (t/is (false? (followed? (-> (swap state :card-2 :placeholder)
                                 (set-fill all other-color))))
          "the new color with one swap lost")
    (t/is (false? (followed? (set-fill state [:card] other-color)))
          "copies not updated yet")
    (t/is (false? (followed? (set-fill state [:card :card-1 :card-2] other-color)))
          "one copy not updated yet")))

(t/deftest one-placeholder-has-to-come-back
  (let [state  (make-filled-state)
        reset? #(done? % :reset :one-reset)
        one    (swap state :card-2 :placeholder)]
    (t/is (false? (reset? state)))
    (t/is (true? (reset? one)) "from the list, instead of with a reset")
    (t/is (false? (reset? (swap one :card-3 :placeholder))) "two came back")
    (t/is (true? (met? one :enough-filled)) "a reload does not fill it again")
    (t/is (false? (met? one :all-filled)) "going back to the change does")))

(t/deftest a-need-leaves-the-contents-that-the-reader-chose
  (let [world (get-world (swap (make-state) :card-1 :hours))
        make  (fn [need] ((get-in cs/tour [:needs need :make]) world))]
    (t/is (empty? (make :first-filled)))
    (t/is (= 2 (count (make :all-filled))))))

;; --- PLAY

(defn- noop-event
  [& _]
  (ptk/reify ::noop-event
    ptk/WatchEvent
    (watch [_ _ _] (rx/empty))))

(defn- emit-all
  [store events]
  (doseq [event events
          :when (some? event)]
    (ptk/emit! store event)))

(defn- solve
  [store step-id]
  (emit-all store ((:solve (get-step step-id)) (get-world @store))))

(t/deftest ^:async show-me-alone-completes-the-exercises
  (let [{:keys [file tour]} (make-plain-fixture)
        store               (ths/setup-store file {:renderer :svg})]
    (await
     (mock/with-mocks*
       {;; The component watcher reads the file data through this lens
        refs/workspace-data        (l/derived dsh/lookup-file-data store)
        ;; Thumbnail renders read the global store, and need a DOM
        st/state                   store
        dwth.wasm/render-thumbnail noop-event
        dwth/update-thumbnail      noop-event
        ;; Runs on a timer that outlives the test
        dwth/clear-thumbnail       (mock/stub (constantly nil))}

       (ptk/emit! store
                  #(assoc % :tour tour)
                  (dw/initialize-edit-watchers)
                  (dwl/watch-component-changes))

       (emit-all store ((:setup cs/tour) (get-world @store)))
       (await (async/wait-for-store store #(some? (get-content @store :card-3)) "the copies"))
       (await (async/settle))
       (t/is (empty? (get-in @store [:workspace-undo :items]))
             "the reader cannot undo the components")

       (doseq [step-id [:select :swap :fill :change :reset]]
         (t/is (false? (step-done? @store step-id)) (str step-id)))

       (solve store :select)
       (await (async/wait-for-store store #(step-done? @store :select) "the content is selected"))

       (solve store :swap)
       (await (async/wait-for-store store #(step-done? @store :swap) "the photo is in the first card"))
       (t/is (true? (step-done? @store :select)) "the content is still selected")

       (solve store :fill)
       (await (async/wait-for-store store #(step-done? @store :fill) "the other cards have contents"))

       (solve store :change)
       (await (async/wait-for-store store #(step-done? @store :change) "the copies follow the main card"))

       (solve store :reset)
       (await (async/wait-for-store store #(step-done? @store :reset) "one card has the placeholder"))
       (await (async/settle))

       (let [file (ths/get-file-from-state @store)]
         (cthf/validate-file! file)
         (t/is (false? (ctk/swapped? (get-content @store :card-3))))
         (t/is (true? (step-done? @store :swap)) "the photo is still there")
         (t/is (empty? (scan/scan file {})) "the copies differ only in what was swapped"))

       (ptk/emit! store
                  (dw/finalize-edit-watchers)
                  (dwpg/finalize-page (:id file) (cthf/current-page-id file)))
       (await (async/settle))))))
