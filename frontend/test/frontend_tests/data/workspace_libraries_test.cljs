;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-test
  "The library events that act on several shapes or components at once, each
   as one undo entry, and the branches of the single-shape events that the
   composable cases do not reach: creating or placing a component with an
   id ref, a blank rename and updating a main that lives in a linked
   library."
  (:require
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.geom.point :as gpt]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.tokens :as ctht]
   [app.common.test-helpers.variants :as cthv]
   [app.common.types.component :as ctk]
   [app.common.types.components-list :as ctkl]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.undo :as dwu]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.composable-tests.interpreter :as ftm]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each ftm/fixture)

(def ^:private main-color "#111111")
(def ^:private override "#222222")

(defn- two-components
  "Components :c1 and :c2, two copies of :c1 (:copy-a, :copy-b) and two plain
   rects."
  []
  (-> (cthf/sample-file :file1)
      (ctho/add-simple-component :c1 :main1 :main1-child
                                 :child-params {:fills (cths/sample-fills-color :fill-color main-color)})
      (ctho/add-simple-component :c2 :main2 :main2-child)
      (cthc/instantiate-component :c1 :copy-a :children-labels [:copy-a-child])
      (cthc/instantiate-component :c1 :copy-b :children-labels [:copy-b-child])
      (ctho/add-rect :rect-a)
      (ctho/add-rect :rect-b)))

(defn- install-file
  [file]
  (ftm/install-situation (tm/make-situation file)))

(defn- shape
  [label]
  (cths/get-shape (ftm/current-file) label))

(defn- shape-by-id
  [id]
  (cths/get-shape-by-id (ftm/current-file) id))

(defn- data
  []
  (:data (ftm/current-file)))

(defn- undo-entries
  []
  (count (get-in @st/state [:workspace-undo :items])))

(defn- step
  "Run `events` and wait until their work drains; fails the test when it
   does not."
  [& events]
  (.then (ftm/await-step (vec events))
         (fn [result]
           (t/is (= :settled result) "the step settled")
           result)))

(defn- select
  [& labels]
  (dws/select-shapes (into (d/ordered-set) (map cthi/id) labels)))

(defn- linked?
  [label]
  (some? (:component-id (shape label))))

(defn- fill
  [label]
  (-> (shape label) :fills first :fill-color))

(defn- set-fill
  [& labels]
  (dwsh/update-shapes (into #{} (map cthi/id) labels)
                      #(assoc % :fills (cths/sample-fills-color :fill-color override))))

(defn- component-count
  []
  (count (ctkl/components-seq (data))))

(t/deftest ^:async detach-components-is-one-undo-entry
  (install-file (two-components))
  (let [before (undo-entries)]
    (t/is (= :settled (await (step (dwl/detach-components [(cthi/id :copy-a) (cthi/id :copy-b)])))))
    (t/is (not (linked? :copy-a)))
    (t/is (not (linked? :copy-b)))
    (t/is (= (inc before) (undo-entries)))
    (await (step dwu/undo))
    (t/is (linked? :copy-a))
    (t/is (linked? :copy-b))))

(t/deftest ^:async detach-selected-components
  (install-file (two-components))
  (t/testing "nothing happens when a selected shape is inside a copy"
    (await (step (select :copy-a :copy-b-child) dwl/detach-selected-components))
    (t/is (linked? :copy-a))
    (t/is (some? (:shape-ref (shape :copy-b-child)))))
  (t/testing "the selected copies are detached"
    (await (step (select :copy-a :copy-b) dwl/detach-selected-components))
    (t/is (not (linked? :copy-a)))
    (t/is (not (linked? :copy-b)))))

(t/deftest ^:async reset-components-is-one-undo-entry
  (install-file (two-components))
  (await (step (set-fill :copy-a-child :copy-b-child)))
  (t/is (= override (fill :copy-a-child)))
  (let [before (undo-entries)]
    (await (step (dwl/reset-components [(cthi/id :copy-a) (cthi/id :copy-b)])))
    (t/is (= main-color (fill :copy-a-child)))
    (t/is (= main-color (fill :copy-b-child)))
    (t/is (= (inc before) (undo-entries)))
    (await (step dwu/undo))
    (t/is (= override (fill :copy-a-child)))
    (t/is (= override (fill :copy-b-child)))))

(defn- copies-of
  [component-label]
  (->> (vals (:objects (cthf/current-page (ftm/current-file))))
       (filter #(and (ctk/instance-head? %)
                     (not (ctk/main-instance? %))
                     (= (cthi/id component-label) (:component-id %))))))

(t/deftest ^:async multi-swap-is-one-undo-entry
  (install-file (two-components))
  (let [before (undo-entries)]
    (await (step (dwl/component-multi-swap [(shape :copy-a) (shape :copy-b)]
                                           (:id (ftm/current-file))
                                           (cthi/id :c2))))
    (t/is (= 0 (count (copies-of :c1))))
    (t/is (= 2 (count (copies-of :c2))))
    (t/is (= (inc before) (undo-entries)))
    (await (step dwu/undo))
    (t/is (= 2 (count (copies-of :c1))))
    (t/is (= 0 (count (copies-of :c2))))))

(t/deftest ^:async add-multiple-components-is-one-undo-entry
  (install-file (two-components))
  (let [before (undo-entries)]
    (await (step (select :rect-a :rect-b) (dwl/add-multiple-components)))
    (t/is (= 4 (component-count)))
    (t/is (= (inc before) (undo-entries)))
    (await (step dwu/undo))
    (t/is (= 2 (component-count)))))

(t/deftest ^:async add-multiple-components-refuses-a-selection-with-a-copy-child
  (install-file (two-components))
  (await (step (select :rect-a :copy-a-child) (dwl/add-multiple-components)))
  (t/is (= 2 (component-count))))

(t/deftest ^:async add-component-sets-the-id-ref
  (install-file (two-components))
  (let [id-ref (atom nil)]
    (await (step (dwl/add-component id-ref [(cthi/id :rect-a)])))
    (t/is (some? (ctkl/get-component (data) @id-ref)))))

(t/deftest ^:async duplicate-component-makes-a-new-main
  (install-file (two-components))
  (await (step (dwl/duplicate-component (:id (ftm/current-file)) (cthi/id :c1))))
  (let [new-component (->> (ctkl/components-seq (data))
                           (remove #(#{(cthi/id :c1) (cthi/id :c2)} (:id %)))
                           first)]
    (t/is (= 3 (component-count)))
    (t/is (some? (shape-by-id (:main-instance-id new-component))))))

(t/deftest ^:async restore-components-is-one-undo-entry
  (install-file (two-components))
  (let [file-id (:id (ftm/current-file))]
    (await (step (dwl/delete-component {:id (cthi/id :c1)})
                 (dwl/delete-component {:id (cthi/id :c2)})))
    (t/is (= 0 (component-count)))
    (let [before (undo-entries)]
      (await (step (dwl/restore-components {(cthi/id :c1) file-id
                                            (cthi/id :c2) file-id})))
      (t/is (= 2 (component-count)))
      (t/is (= (inc before) (undo-entries))))))

;; Scenario: a set and its variants are deleted, and one variant is restored,
;; now on the page. Proves: undo removes it and redo brings it back.
(t/deftest ^:async redo-of-a-restored-variant-whose-set-is-gone
  (install-file (-> (cthf/sample-file :file1)
                    (cthv/add-variant :set :c1 :main1 :c2 :main2)))
  (await (step (dwl/delete-component {:id (cthi/id :c1)})
               (dwl/delete-component {:id (cthi/id :c2)})))
  (t/is (nil? (shape :set)))
  (await (step (dwl/restore-component (:id (ftm/current-file)) (cthi/id :c1))))
  (t/is (some? (shape :main1)))
  (await (step dwu/undo))
  (t/is (nil? (shape :main1)))
  (t/is (= 0 (component-count)))
  (await (step dwu/redo))
  (t/is (some? (shape :main1)))
  (t/is (= 1 (component-count))))

(defn- install-library-copy
  []
  (let [library (-> (cthf/sample-file :library :is-shared true)
                    (ctho/add-simple-component :lib-c :lib-main :lib-main-child))
        file    (-> (cthf/sample-file :file1)
                    (cthc/instantiate-component :lib-c :copy :library library
                                                :children-labels [:copy-child]))]
    (ftm/install-situation (-> (tm/make-situation file)
                               (tm/with-aux-files {(:id library) library})))
    (:id library)))

(t/deftest ^:async update-component-of-a-library-main
  (let [library-id (install-library-copy)]
    (await (step (set-fill :copy-child)))
    (await (step (dwl/update-component (cthi/id :copy))))
    (let [library' (get-in @st/state [:files library-id])]
      (t/is (= override (-> (cths/get-shape library' :lib-main-child) :fills first :fill-color))))
    (t/testing "a shape that is not a head pushes nothing"
      (await (step (dwsh/update-shapes #{(cthi/id :copy-child)}
                                       #(assoc % :fills (cths/sample-fills-color :fill-color "#333333")))))
      (await (step (dwl/update-component (cthi/id :copy-child))))
      (let [library' (get-in @st/state [:files library-id])]
        (t/is (= override (-> (cths/get-shape library' :lib-main-child) :fills first :fill-color))))
      (t/is (= "#333333" (fill :copy-child))))))

(t/deftest ^:async rename-component-to-a-blank-name
  (install-file (two-components))
  (let [before (:name (ctkl/get-component (data) (cthi/id :c1)))]
    (await (step (dwl/rename-component (cthi/id :c1) "   ")))
    (t/is (= before (:name (ctkl/get-component (data) (cthi/id :c1)))))))

(t/deftest ^:async instantiate-component-sets-the-id-ref
  (install-file (two-components))
  (let [id-ref (atom nil)]
    (await (step (dwl/instantiate-component (:id (ftm/current-file)) (cthi/id :c2)
                                            (gpt/point 0 0) {:id-ref id-ref :origin "plugin"})))
    (t/is (= (cthi/id :c2) (:component-id (shape-by-id @id-ref))))))

(defn- library-with-radius-token
  "A shared library whose token `radius` is 25, and its component :lib-c,
   whose main applies it."
  []
  (-> (ctht/sample-file-with-tokens
       :file-id :library
       :is-shared true
       :lib-fn #(-> %
                    (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :lib-set) :name "lib-set"))
                    (ctob/add-theme (ctob/make-token-theme :id (cthi/new-id! :lib-theme)
                                                           :name "lib-theme"
                                                           :sets #{"lib-set"}))
                    (ctob/add-token (cthi/id :lib-set)
                                    (ctob/make-token :id (cthi/new-id! :radius)
                                                     :name "radius"
                                                     :type :border-radius
                                                     :value 25)))
       :status-fn #(ctos/set-tokens-status % #{(cthi/id :lib-theme)} #{(cthi/id :lib-set)}))
      (ctho/add-frame :lib-main)
      (ctht/apply-token-to-shape :lib-main "radius" [:r1 :r2 :r3 :r4] [:r1 :r2 :r3 :r4] 25)
      (cthc/make-component :lib-c :lib-main)))

(defn- delete-main
  [file label]
  (let [page (cthf/current-page file)
        [_ changes] (cls/generate-delete-shapes (pcb/empty-changes)
                                                file
                                                page
                                                (:objects page)
                                                #{(cthi/id label)}
                                                {})]
    (cthf/apply-changes file changes)))

;; Scenario: a library main that applies a token is deleted, the token
;; changes, and a consumer restores the main. Proves: the restored main
;; takes the current value of the token, not the one it had when deleted.
(t/deftest ^:async restoring-a-library-main-takes-the-current-token-values
  (let [library  (library-with-radius-token)
        file     (-> (cthf/sample-file :file1)
                     (cthc/instantiate-component :lib-c :copy :library library))
        library' (-> library
                     (delete-main :lib-main)
                     (ctht/update-tokens-lib #(ctob/update-token % (cthi/id :lib-set) (cthi/id :radius)
                                                                 (fn [token] (assoc token :value 50)))))]
    (ftm/install-situation (-> (tm/make-situation file)
                               (tm/with-aux-files {(:id library') library'})))
    (swap! st/state #(assoc-in % [:files (:id library') :library-link-id] [(:workspace-load-id %) (uuid/next)]))
    (await (step (dwl/restore-component (:id library') (cthi/id :lib-c))))
    (let [main (cths/get-shape (get-in @st/state [:files (:id library')]) :lib-main)]
      (t/is (= [50 50 50 50] ((juxt :r1 :r2 :r3 :r4) main))))))

(defn- ^:async emitted-events
  [state event]
  (let [events (atom [])]
    (await (async/observe (ptk/watch event state (rx/subject)) :on-next #(swap! events conj %)))
    @events))

(t/deftest ^:async marking-the-library-before-acceptance-preserves-overrides-and-history
  (let [library-id (install-library-copy)
        copy-id    (cthi/id :copy)
        accepted   (dwl/update-component-sync copy-id library-id)]
    (await (step (set-fill :copy-child)))
    (swap! st/state assoc-in [:files library-id :deleted-at] (js/Date.))
    (let [before (select-keys @st/state [:files :workspace-undo])]
      (t/is (seq (:touched (shape :copy-child))))
      (t/is (empty? (await (emitted-events @st/state accepted))))
      (await (step accepted (dwl/update-component copy-id)))
      (t/is (= before (select-keys @st/state [:files :workspace-undo]))))
    (let [id-ref (atom nil)]
      (await (step (dwl/instantiate-component library-id (cthi/id :lib-c)
                                              (gpt/point 0 0) {:id-ref id-ref :origin "plugin"})))
      (t/is (= library-id (:component-file (shape-by-id @id-ref)))))
    (swap! st/state update-in [:files library-id] dissoc :deleted-at)
    (await (step (dwl/update-component-sync copy-id library-id)))
    (t/is (= override (-> (get-in @st/state [:files library-id])
                          (cths/get-shape :lib-main-child) :fills first :fill-color)))))

(t/deftest ^:async accepting-an-old-target-does-not-update-the-current-main
  (let [library-id (install-library-copy)
        copy-id    (cthi/id :copy)]
    (await (step (set-fill :copy-child)))
    (let [before (select-keys @st/state [:files :workspace-undo])]
      (t/is (= library-id (:component-file (shape :copy))))
      (await (step (dwl/update-component-sync copy-id (:current-file-id @st/state))))
      (t/is (= before (select-keys @st/state [:files :workspace-undo]))))))

(t/deftest ^:async a-failed-library-refresh-blocks-restore-before-undo
  (let [library (-> (cthf/sample-file :library :is-shared true)
                    (ctho/add-simple-component :lib-c :lib-main :lib-main-child))
        file    (-> (two-components)
                    (cthc/instantiate-component :lib-c :copy :library library)
                    (delete-main :main1))
        id      (:id library)
        single  (dwl/restore-component id (cthi/id :lib-c))
        mixed   (dwl/restore-components {(cthi/id :c1) (:id file) (cthi/id :lib-c) id})
        lists   (atom 0)]
    (ftm/install-situation (tm/make-situation file))
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [cmd _]
                   (case cmd
                     :get-file-libraries (if (= 1 (swap! lists inc))
                                           (rx/of [{:id id :name "Library"}])
                                           (rx/throw (ex-info "Refresh failed" {:type :network})))
                     :get-file (rx/throw (ex-info "Unavailable" {:type :not-found}))
                     :get-file-object-thumbnails (rx/of {}))))}
       (await (step (#'dw/fetch-libraries (:id file) #{})))
       (t/is (= 2 @lists))
       (t/is (= id (get-in @st/state [:files id :id])))
       (t/is (nil? (get-in @st/state [:files id :data])))
       (let [before (select-keys @st/state [:files :workspace-undo])]
         (t/is (empty? (await (emitted-events @st/state mixed))))
         (t/is (empty? (await (emitted-events @st/state single))))
         (await (step mixed single))
         (t/is (= before (select-keys @st/state [:files :workspace-undo]))))))
    (await (step (dwl/restore-component (:id file) (cthi/id :c1))))
    (t/is (some? (shape :main1)))))

(t/deftest ^:async a-marked-library-blocks-the-whole-restore-selection
  (let [library (-> (cthf/sample-file :library :is-shared true)
                    (ctho/add-simple-component :lib-c :lib-main :lib-main-child)
                    (delete-main :lib-main)
                    (assoc :deleted-at (js/Date.)))
        file    (delete-main (two-components) :main1)
        batch   {(cthi/id :c1) (:id file) (cthi/id :lib-c) (:id library)}]
    (ftm/install-situation (-> (tm/make-situation file)
                               (tm/with-aux-files {(:id library) library})))
    (swap! st/state #(assoc-in % [:files (:id library) :library-link-id] [(:workspace-load-id %) (uuid/next)]))
    (let [before (select-keys @st/state [:files :workspace-undo])]
      (t/is (empty? (await (emitted-events @st/state (dwl/restore-components batch)))))
      (await (step (dwl/restore-components batch)
                   (dwl/restore-component (:id library) (cthi/id :lib-c))))
      (t/is (= before (select-keys @st/state [:files :workspace-undo]))))))

(t/deftest ^:async delayed-navigation-rechecks-the-library-after-restore
  (let [library-id (install-library-copy)
        state      @st/state
        component  (get-in state [:files library-id :data :components (cthi/id :lib-c)])
        event      (dwl/go-to-component-file library-id component true)
        marked     (assoc-in state [:files library-id :deleted-at] (js/Date.))]
    (t/is (empty? (await (emitted-events marked event))))
    (t/is (= [:app.main.router/navigate] (mapv ptk/type (await (emitted-events state event)))))))

(t/deftest ^:async marked-library-still-supplies-reset-and-sync
  (let [library-id (install-library-copy)
        page-id    (get-in @st/state [:files library-id :data :pages 0])
        fills      (cths/sample-fills-color :fill-color main-color)]
    (swap! st/state assoc-in [:files library-id :deleted-at] (js/Date.))
    (await (step (set-fill :copy-child)))
    (await (step (dwl/reset-component (cthi/id :copy))))
    (t/is (empty? (:touched (shape :copy-child))))
    (swap! st/state assoc-in [:files library-id :data :pages-index page-id :objects
                              (cthi/id :lib-main-child) :fills] fills)
    (await (step (dwl/sync-file (:current-file-id @st/state) library-id :components (cthi/id :lib-c))))
    (t/is (= main-color (fill :copy-child)))))

(t/deftest ^:async delegated-update-retains-the-accepted-file
  (let [library-id (install-library-copy)
        copy-id    (cthi/id :copy)
        state      @st/state
        events     (await (emitted-events state (dwl/update-component-sync copy-id library-id)))
        delegated  (d/seek (ptk/type? ::dwl/update-component) events)
        file-id    (:current-file-id state)
        page-id    (:current-page-id state)
        changed    (assoc-in state [:files file-id :data :pages-index page-id :objects copy-id :component-file]
                             file-id)]
    (t/is (some? delegated))
    (t/is (empty? (await (emitted-events changed delegated))))))
