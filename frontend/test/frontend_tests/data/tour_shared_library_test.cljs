;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.tour-shared-library-test
  (:require
   [app.common.data :as d]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.time :as ct]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape :as cts]
   [app.common.types.shape-tree :as ctst]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.modal :as modal]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.tours.shared-library :as sl]
   [app.main.data.workspace.tours.world :as tw]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(def ^:private kit-color "#14746f")
(def ^:private other-color "#d1495b")

;; --- HELPERS

(defn- get-roles
  [shapes]
  (into {}
        (keep (fn [{:keys [id] :as shape}]
                (when-let [role (:tour/role shape)]
                  [role id])))
        shapes))

(defn- make-file
  "A file with `shapes` laid in its page, as the engine leaves it."
  [label shapes]
  (let [file    (cthf/sample-file label)
        page-id (cthf/current-page-id file)]
    (reduce (fn [file {:keys [id frame-id parent-id] :as shape}]
              (update file :data ctpl/update-page page-id
                      #(ctst/add-shape id (dissoc shape :tour/role) % frame-id parent-id nil true)))
            file
            shapes)))

(defn- make-fixture
  "The two files of the tour, fresh, and the `:tour` of the state in the
  kit."
  []
  (let [kit-shapes    ((:scene sl/tour))
        design-shapes ((get-in sl/tour [:places :design :scene]))
        kit           (make-file :kit kit-shapes)
        design        (make-file :design design-shapes)
        make-place    (fn [file]
                        {:team-id uuid/zero
                         :file-id (:id file)
                         :page-id (cthf/current-page-id file)})]
    {:kit    kit
     :design design
     :tour   {:id     :shared-library
              :place  :home
              :places {:home   (make-place kit)
                       :design (make-place design)}
              :roles  (merge (get-roles kit-shapes)
                             (get-roles design-shapes))}}))

(defn- link
  "`kit` as the state holds it once `design` is connected to it."
  [kit design]
  (assoc kit
         :library-of (:id design)
         :synced-at (ct/inst 0)))

(defn- make-state
  "The state with the file of `place` open."
  [{:keys [kit design tour]} place]
  (let [{:keys [file-id page-id]} (get-in tour [:places place])]
    {:current-file-id  file-id
     :current-page-id  page-id
     :files            {(:id kit)    (cond-> kit
                                       (= :design place) (link design))
                        (:id design) design}
     :tour             (assoc tour :place place)
     :workspace-layout #{:sitemap :layers}
     :workspace-local  {:selected (d/ordered-set)
                        :vport    {:width 1260 :height 1080}}}))

(defn- get-world
  [state]
  (tw/get-world state (:observe sl/tour)))

(defn- get-role
  [state role]
  (get-in state [:tour :roles role]))

(defn- objects-path
  [state place]
  (let [{:keys [file-id page-id]} (get-in state [:tour :places place])]
    [:files file-id :data :pages-index page-id :objects]))

(defn- update-role
  [state place role f & args]
  (apply update-in state (conj (objects-path state place) (get-role state role)) f args))

(defn- get-step
  [step-id]
  (d/seek #(= step-id (:id %)) (:steps sl/tour)))

(defn- done?
  [state step-id task-id]
  (let [task (d/seek #(= task-id (:id %)) (:tasks (get-step step-id)))]
    ((:done? task) (get-world state))))

(defn- step-done?
  [state step-id]
  (let [world (get-world state)]
    (every? #((:done? %) world) (:tasks (get-step step-id)))))

(defn- make-main
  [shape]
  (assoc shape
         :main-instance true
         :component-root true
         :component-id (cthi/id :component)))

(defn- make-fills
  [color]
  [{:fill-color color :fill-opacity 1}])

(defn- make-design-state
  "The design open, with the button of the kit a component."
  []
  (cthi/new-id! :component)
  (-> (make-state (make-fixture) :design)
      (update-role :home :button make-main)))

(defn- change-kit
  [state color]
  (update-role state :home :button assoc :fills (make-fills color)))

(defn- add-copy
  "A copy of the button in the empty place, moved by `dx` and `dy`."
  [state {:keys [dx dy color text touched]
          :or   {dx 0 dy 0 color kit-color}}]
  (let [slot  (tw/get-shape (get-world state) :slot)
        main  (get-in state (conj (objects-path state :home) (get-role state :label)))
        attrs {:x (+ (:x slot) dx) :y (+ (:y slot) dy)
               :width (:width slot) :height (:height slot)}
        label (-> (cts/setup-shape (merge attrs {:type :text :name "Label"}))
                  (assoc :content (cond-> (:content main)
                                    (some? text) (txt/change-text text))
                         :shape-ref (:id main)
                         :touched touched))
        copy  (-> (cts/setup-shape (merge attrs {:type :frame :name "Button"
                                                 :fills (make-fills color)}))
                  (assoc :shape-ref (get-role state :button)
                         :component-id (cthi/id :component)
                         :shapes [(:id label)]))]
    (update-in state (objects-path state :design) assoc
               (:id copy) copy
               (:id label) (assoc label :parent-id (:id copy) :frame-id (:id copy)))))

(def ^:private own-text
  {:text "Pay" :touched #{:content-group :text-content-text}})

;; --- DEFINITION

(t/deftest the-scenes-hold-valid-shapes-and-name-different-roles
  (let [kit    ((:scene sl/tour))
        design ((get-in sl/tour [:places :design :scene]))
        shapes (into kit design)]
    (doseq [shape shapes]
      (t/is (some? (cts/check-shape (dissoc shape :tour/role)))))
    (t/is (= (count shapes) (count (into #{} (map :id) shapes))))
    (t/is (= #{:kit :button :label} (set (keys (get-roles kit)))))
    (t/is (= #{:search :details :checkout :slot} (set (keys (get-roles design)))))))

(t/deftest only-the-parts-of-the-exercise-can-be-picked
  (doseq [shapes [((:scene sl/tour)) ((get-in sl/tour [:places :design :scene]))]
          shape  shapes
          :when  (not (contains? #{:kit :button :label :search :details :checkout} (:tour/role shape)))]
    (t/is (true? (:blocked shape)) (:name shape))))

(t/deftest steps-point-at-shapes-of-their-file-and-need-what-the-tour-can-make
  (let [steps (:steps sl/tour)
        roles {:home   (get-roles ((:scene sl/tour)))
               :design (get-roles ((get-in sl/tour [:places :design :scene])))}]
    (t/is (= (count steps) (count (into #{} (map :id) steps))))
    (doseq [{:keys [id anchor needs place]} steps]
      (when-let [role (:shape anchor)]
        (t/is (contains? (get roles (or place :home)) role) (str id)))
      (t/is (every? #(contains? (:needs sl/tour) %) needs) (str id)))))

(t/deftest a-step-needs-what-the-steps-before-it-ask-for
  (t/is (= {:welcome   nil
            :component nil
            :publish   [:component]
            :connect   [:component :published]
            :place     [:component :published :connected]
            :label     [:component :published :connected :placed]
            :change    [:component :published :connected :placed :labelled]
            :update    [:component :published :connected :placed :labelled :changed]}
           (into {} (map (juxt :id :needs)) (:steps sl/tour)))))

;; --- PREDICATES

(t/deftest no-task-is-done-on-the-fresh-scenes
  (let [fixture (make-fixture)
        states  {:home   (make-state fixture :home)
                 ;; Before the kit is connected
                 :design (update (make-state fixture :design) :files
                                 dissoc (:id (:kit fixture)))}]
    (doseq [{step-id :id :keys [tasks place]} (:steps sl/tour)
            {task-id :id} tasks]
      (t/is (false? (done? (get states (or place :home)) step-id task-id))
            (str step-id " " task-id)))
    (doseq [[need {:keys [met? place]}] (:needs sl/tour)]
      (t/is (false? (met? (get-world (get states (or place :home))))) (str need)))))

(t/deftest predicates-and-events-survive-an-empty-world
  (doseq [world [{} (get-world {})]]
    (doseq [{:keys [id tasks solve enter]} (conj (:steps sl/tour)
                                                 (assoc (:recap sl/tour) :id :recap))]
      (doseq [task tasks]
        (t/is (false? ((:done? task) world)) (str id " " (:id task))))
      (doseq [events [solve enter]
              :when (some? events)]
        (let [result (events world)]
          (t/is (or (nil? result) (sequential? result)) (str id)))))
    (doseq [[need {:keys [met? make]}] (:needs sl/tour)]
      (t/is (false? (met? world)) (str need))
      (t/is (nil? (make world)) (str need)))))

(t/deftest the-button-or-a-board-around-it-has-to-be-the-component
  (cthi/new-id! :component)
  (let [state (make-state (make-fixture) :home)
        done? #(done? % :component :component)]
    (t/is (true? (done? (update-role state :home :button make-main))))
    (t/is (false? (done? (update-role state :home :label make-main))) "only its text")
    (t/is (false? (done? (update-role state :home :kit make-main))) "the whole kit")
    (let [around-id (uuid/next)
          around    (-> (cts/setup-shape {:type :frame :name "Component 1"
                                          :x 0 :y 0 :width 400 :height 200})
                        (assoc :id around-id
                               :parent-id (get-role state :kit))
                        (make-main))]
      (t/is (true? (done? (-> state
                              (assoc-in (conj (objects-path state :home) around-id) around)
                              (update-role :home :button assoc :parent-id around-id))))
            "a board around it"))))

(t/deftest publishing-shows-in-the-file
  (let [state  (make-state (make-fixture) :home)
        kit-id (:current-file-id state)
        shared (assoc-in state [:files kit-id :is-shared] true)
        open   (assoc state ::modal/modal {:type :libraries-dialog})]
    (t/is (true? (done? shared :publish :published)))
    (t/is (true? (step-done? shared :publish)) "a published kit asks for nothing more")
    (t/is (true? (done? open :publish :dialog)))
    (t/is (false? (done? open :publish :published)))))

(t/deftest the-kit-has-to-be-loaded-and-connected-to-the-design
  (let [state  (make-state (make-fixture) :design)
        kit    [:files (get-in state [:tour :places :home :file-id])]
        done?  #(done? % :connect :connected)]
    (t/is (true? (done? state)))
    (t/is (false? (done? (update-in state kit dissoc :data))) "still loading")
    (t/is (false? (done? (update-in state kit dissoc :library-of))) "left from the visit to the kit")))

(t/deftest the-copy-has-to-be-in-the-empty-place
  (let [state   (make-design-state)
        placed? #(done? % :place :placed)]
    (t/is (true? (placed? (add-copy state {}))))
    (t/is (true? (placed? (add-copy state {:dx 30 :dy -12}))) "a little off")
    (t/is (false? (placed? (add-copy state {:dy -200}))) "elsewhere on the screen")
    (t/is (false? (placed? (add-copy state {:dx -760}))) "on another screen")
    (t/is (false? (placed? (assoc-in (add-copy state {}) [:tour :roles :button] (uuid/next))))
          "a copy of something else")
    (t/is (true? (placed? (-> (add-copy state {:dy -200})
                              (update-in (objects-path state :design)
                                         dissoc (get-role state :slot)))))
          "without the outline, the screen is the place")))

(t/deftest the-text-has-to-be-an-override
  (let [state     (make-design-state)
        labelled? #(done? (add-copy state %) :label :labelled)]
    (t/is (true? (labelled? own-text)))
    (t/is (true? (labelled? (assoc own-text :dy -200))) "wherever the copy is")
    (t/is (false? (labelled? {})) "as in the kit")
    (t/is (false? (labelled? {:touched #{:content-group}})) "only its style")
    (t/is (false? (labelled? {:touched (:touched own-text)})) "the text of the kit again")
    (t/is (false? (labelled? (assoc own-text :text " "))) "no text")))

(t/deftest the-button-has-to-look-different
  (cthi/new-id! :component)
  (let [state (-> (make-state (make-fixture) :home)
                  (update-role :home :button make-main))
        with  #(done? (update-role state :home :button assoc :fills %) :change :changed)]
    (t/is (true? (with (make-fills other-color))))
    (t/is (true? (with [{:fill-color kit-color :fill-opacity 0.5}])) "another opacity")
    (t/is (true? (with [])) "no fill")
    (t/is (false? (with (make-fills (str/upper kit-color)))) "the same color in capitals")
    (t/is (false? (with [{:fill-color kit-color
                          :fill-opacity 1
                          :fill-color-ref-id (uuid/next)
                          :fill-color-ref-file (uuid/next)}]))
          "the same color from a library")))

(t/deftest the-update-has-to-keep-the-text-of-the-copy
  (let [state    (make-design-state)
        changed  (change-kit state other-color)
        updated? #(done? %1 :update :updated)
        new-look {:color other-color}]
    (t/is (true? (updated? (add-copy changed (merge own-text new-look)))))
    (t/is (true? (updated? (add-copy changed (merge own-text {:color (str/upper other-color)})))))
    (t/is (false? (updated? (add-copy changed new-look))) "the new color without its text")
    (t/is (false? (updated? (add-copy changed own-text))) "its text with the old color")
    (t/is (false? (updated? (add-copy state own-text))) "the kit has not changed")
    (t/is (false? (updated? (add-copy state (merge own-text new-look))))
          "a color given by hand to the copy alone")
    (t/is (false? (updated? (-> changed
                                (add-copy own-text)
                                (add-copy new-look))))
          "each half in another copy")))

;; --- PLAY

(defn- make-store
  [{:keys [kit design tour]} place]
  (let [file  (if (= :home place) kit design)
        store (ths/setup-store file {:renderer  :svg
                                     :libraries (when (= :design place)
                                                  [(link kit design)])})]
    (ptk/emit! store #(assoc % :tour (assoc tour :place place)))
    store))

(defn- emit-all
  [store events]
  (doseq [event events]
    (ptk/emit! store event)))

(defn- solve
  [store step-id]
  (emit-all store ((:solve (get-step step-id)) (get-world @store))))

(defn- undo
  "What the step takes back besides the undo history."
  [store step-id before]
  (emit-all store ((:undo (get-step step-id)) (get-world @store) before)))

(defn- close-store
  "Ends the work that waits for the save of a sync."
  [store]
  (ptk/emit! store (ptk/data-event ::dw/finalize-workspace)))

(defn- get-commands
  []
  (mapv :cmd @mock/rpc-calls))

(t/deftest ^:async show-me-publishes-and-takes-it-back
  (await
   (mock/with-mocks*
     {rp/cmd! mock/rpc-cmd-mock}
     (let [store  (make-store (make-fixture) :home)
           before (get-world @store)]
       (solve store :publish)
       (await (async/wait-for-store store #(step-done? @store :publish) "the kit is published"))

       (undo store :publish before)
       (await (async/settle))
       (t/is (false? (done? @store :publish :published)))
       (t/is (false? (done? @store :publish :dialog)))
       (t/is (= [true false]
                (into []
                      (comp (filter #(= :set-file-shared (:cmd %)))
                            (map #(get-in % [:params :is-shared])))
                      @mock/rpc-calls)))))))

(t/deftest ^:async taking-back-a-solution-leaves-a-kit-that-was-already-published
  (await
   (mock/with-mocks*
     {rp/cmd! mock/rpc-cmd-mock}
     (let [fixture (update (make-fixture) :kit assoc :is-shared true)
           store   (make-store fixture :home)
           before  (get-world @store)]
       (undo store :publish before)
       (await (async/settle))
       (t/is (true? (done? @store :publish :published)))
       (t/is (empty? (get-commands)))))))

(t/deftest ^:async a-kit-that-is-connected-but-still-loading-is-not-connected-again
  (let [fixture (make-fixture)
        connect (get-in sl/tour [:needs :connected :make])
        linked  (atom nil)
        run     (^:async fn [libraries]
                  (let [store (make-store fixture :design)]
                    (reset! linked libraries)
                    (reset! mock/rpc-calls [])
                    (ptk/emit! store #(update % :files dissoc (:id (:kit fixture))))
                    (emit-all store (connect (get-world @store)))
                    (await (async/settle))
                    ;; Stops the second question
                    (ptk/emit! store (ptk/data-event ::dw/finalize-workspace))
                    (get-commands)))]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [cmd params & _]
                   (swap! mock/rpc-calls conj {:cmd cmd :params params})
                   (if (= :get-file-libraries cmd)
                     (rx/of @linked)
                     (rx/empty))))}
       (t/is (= [:get-file-libraries :link-file-to-library] (await (run []))))
       (t/is (= [:get-file-libraries] (await (run [(select-keys (:kit fixture) [:id])]))))))))

(t/deftest ^:async a-reader-who-never-opens-the-kit-finds-it-changed
  (await
   (mock/with-mocks*
     {rp/cmd! mock/rpc-cmd-mock}
     (let [{:keys [kit design] :as fixture} (make-fixture)
           kit-store (make-store fixture :home)
           get-kit   #(get-in (deref %) [:files (:id kit)])]
       (solve kit-store :component)
       (await (async/wait-for-store kit-store #(step-done? @kit-store :component)
                                    "the button is a component"))

       (let [store        (make-store (assoc fixture :kit (get-kit kit-store)) :design)
             component-id (get-in (get-world @store) [:observed :component-id])
             get-date     #(get-in (get-kit store) [:data :components component-id :modified-at])
             before       (get-date)
             {:keys [place make met?]} (get-in sl/tour [:needs :changed])]
         (t/is (= (:id design) (:current-file-id @store)))
         (t/is (= (:place (get-step :update)) place)
               "made in the file where the step happens")
         (t/is (false? (met? (get-world @store))))

         (emit-all store (make (get-world @store)))
         (await (async/wait-for-store store #(met? (get-world @store))
                                      "the button of the kit has another color"))
         (t/is (not= before (get-date)) "so Penpot offers the update")
         (close-store store))
       (close-store kit-store)))))

(t/deftest ^:async show-me-alone-completes-the-exercises-on-the-canvas
  (await
   (mock/with-mocks*
     {rp/cmd! mock/rpc-cmd-mock}
     (let [{:keys [kit design] :as fixture} (make-fixture)
           get-kit   #(get-in (deref %) [:files (:id kit)])
           kit-store (make-store fixture :home)]
       (solve kit-store :component)
       (await (async/wait-for-store kit-store #(step-done? @kit-store :component)
                                    "the button is a component"))

       (let [store    (make-store (assoc fixture :kit (get-kit kit-store)) :design)
             get-copy #(first (#'sl/get-copies (get-world @store)))]
         (solve store :place)
         (await (async/wait-for-store store #(step-done? @store :place) "the copy is in its place"))
         (t/is (= (get-role @store :checkout) (:parent-id (get-copy))) "inside the screen")
         (t/is (false? (step-done? @store :label)))

         (solve store :label)
         (await (async/wait-for-store store #(step-done? @store :label) "the copy has its own text"))

         (solve kit-store :change)
         (await (async/wait-for-store kit-store #(step-done? @kit-store :change)
                                      "the button of the kit has another color"))

         ;; What the reader finds on the way back to the design, as if it had
         ;; been up to date
         (ptk/emit! store #(assoc-in % [:files (:id kit)]
                                     (assoc (link (get-kit kit-store) design)
                                            :modified-at (ct/now)
                                            :synced-at (js/Date. (+ (js/Date.now) 60000)))))
         (t/is (false? (step-done? @store :update)))

         (undo store :update (get-world @store))
         (await (async/wait-for-store store #(= :sync-dialog (get-in @store [:notification :tag]))
                                      "Penpot offers the update again"))

         (solve store :update)
         (await (async/wait-for-store store #(step-done? @store :update) "the copy is up to date"))
         (t/is (= other-color (str/lower (get-in (get-copy) [:fills 0 :fill-color]))))
         (close-store store))
       (close-store kit-store)))))
