;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-shape-layout-test
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.logic.shapes :as cls]
   [app.common.schema :as sm]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.modifiers :as ctm]
   [app.common.types.shape.layout :as ctl]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace.modifiers :as dwm]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.features :as features]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [potok.v2.core :as ptk]))

(def ^:private valid-layout-padding?
  (sm/lazy-validator ctl/schema:layout-attrs))

(t/deftest update-shape-layout-patches-one-padding-side
  (let [shape  {:layout :flex
                :layout-padding-type :multiple
                :layout-padding {:p1 1 :p2 2 :p3 3 :p4 4}}
        result (dwsl/update-shape-layout shape {:layout-padding {:p1 12}})]
    (t/is (= {:p1 12 :p2 2 :p3 3 :p4 4} (:layout-padding result)))))

(t/deftest update-shape-layout-completes-a-missing-padding
  ;; Regression for https://github.com/penpot/penpot/issues/12463.
  ;; A layout without padding (made through the API) saved `{:p1 12}`
  ;; after setting one side, and the backend rejected the shape.
  (let [shape  {:layout :flex :layout-padding-type :multiple}
        result (dwsl/update-shape-layout shape {:layout-padding {:p1 12}})]
    (t/is (= {:p1 12 :p2 0 :p3 0 :p4 0} (:layout-padding result)))
    (t/is (valid-layout-padding? (select-keys result [:layout-padding])))))

(t/deftest update-shape-layout-leaves-padding-alone-for-other-changes
  (let [shape  {:layout :flex}
        result (dwsl/update-shape-layout shape {:layout-gap {:row-gap 4}})]
    (t/is (not (contains? result :layout-padding)))
    (t/is (= {:row-gap 4} (:layout-gap result)))))

(t/deftest update-shape-layout-completes-a-padding-side-cleared-to-nil
  (let [shape  {:layout :flex
                :layout-padding-type :multiple
                :layout-padding {:p1 1 :p2 2 :p3 3 :p4 4}}
        result (dwsl/update-shape-layout shape {:layout-padding {:p1 nil}})]
    (t/is (= {:p1 0 :p2 2 :p3 3 :p4 4} (:layout-padding result)))
    (t/is (valid-layout-padding? (select-keys result [:layout-padding])))))

(t/deftest update-shape-layout-removes-padding-when-the-whole-value-is-nil
  (let [shape  {:layout :flex
                :layout-padding-type :multiple
                :layout-padding {:p1 1 :p2 2 :p3 3 :p4 4}}
        result (dwsl/update-shape-layout shape {:layout-padding nil})]
    (t/is (not (contains? result :layout-padding)))))

(t/deftest update-shape-layout-completes-a-stored-partial-padding
  ;; A board saved with a partial padding before the fix is completed by
  ;; any later layout change, not only by a padding one.
  (let [shape  {:layout :flex
                :layout-padding-type :multiple
                :layout-padding {:p1 12}}
        result (dwsl/update-shape-layout shape {:layout-gap {:row-gap 4}})]
    (t/is (= {:p1 12 :p2 0 :p3 0 :p4 0} (:layout-padding result)))
    (t/is (valid-layout-padding? (select-keys result [:layout-padding])))))

(defn- setup-nested-fill-file
  "A row board with a fill column board that holds a fill rect."
  []
  (-> (cthf/sample-file :file1 :page-label :page1)
      (ctho/add-frame :frame
                      :x 0 :y 0 :width 100 :height 40
                      :layout :flex
                      :layout-flex-dir :row)
      (ctho/add-frame :inner
                      :parent-label :frame
                      :width 60 :height 40
                      :layout :flex
                      :layout-flex-dir :column
                      :layout-item-h-sizing :fill
                      :layout-item-v-sizing :fix)
      (cths/add-sample-shape :child
                             :type :rect
                             :parent-label :inner
                             :width 60 :height 16
                             :layout-item-h-sizing :fill
                             :layout-item-v-sizing :fix)))

(t/deftest update-layout-child-hug-fixes-only-direct-fill-children
  (t/async
    done
    (let [file  (setup-nested-fill-file)
          store (ths/setup-store file)
          event (dwsl/update-layout-child [(cthi/id :frame)]
                                          {:layout-item-h-sizing :auto})]
      (ths/run-store
       store done [event]
       (fn [new-state]
         (let [file' (ths/get-file-from-state new-state)
               inner (cths/get-shape file' :inner)
               child (cths/get-shape file' :child)]
           (t/is (= :fix (:layout-item-h-sizing inner))
                 "the fill direct child of the hug board becomes fix")
           (t/is (= :fill (:layout-item-h-sizing child))
                 "the fill grandchild keeps its sizing")))))))

(defn- setup-hug-column-file
  "A column board hugging its width, with a fixed rect and a fill rect.
  `extra?` adds a second fixed rect."
  [extra?]
  (cond-> (-> (cthf/sample-file :file1)
              (ctho/add-frame :frame
                              :x 0 :y 0 :width 80 :height 200
                              :layout :flex
                              :layout-flex-dir :column
                              :layout-item-h-sizing :auto
                              :layout-item-v-sizing :fix)
              (cths/add-sample-shape :fixed
                                     :type :rect
                                     :parent-label :frame
                                     :width 80 :height 20
                                     :layout-item-h-sizing :fix
                                     :layout-item-v-sizing :fix)
              (cths/add-sample-shape :filled
                                     :type :rect
                                     :parent-label :frame
                                     :width 80 :height 20
                                     :layout-item-h-sizing :fill
                                     :layout-item-v-sizing :fix))
    extra?
    (cths/add-sample-shape :other
                           :type :rect
                           :parent-label :frame
                           :width 80 :height 20
                           :layout-item-h-sizing :fix
                           :layout-item-v-sizing :fix)))

(t/deftest update-layout-child-absolute-fixes-a-hug-board-left-with-fill-children
  (t/async
    done
    (let [file  (setup-hug-column-file false)
          store (ths/setup-store file)
          event (dwsl/update-layout-child [(cthi/id :fixed)]
                                          {:layout-item-absolute true})]
      (ths/run-store
       store done [event]
       (fn [new-state]
         (let [file'   (ths/get-file-from-state new-state)
               frame   (cths/get-shape file' :frame)
               filled  (cths/get-shape file' :filled)]
           (t/is (= :fix (:layout-item-h-sizing frame))
                 "the board stops hugging")
           (t/is (= :fill (:layout-item-h-sizing filled))
                 "the remaining child keeps its fill")))))))

(t/deftest update-layout-child-absolute-keeps-hug-when-another-child-sizes-the-board
  (t/async
    done
    (let [file  (setup-hug-column-file true)
          store (ths/setup-store file)
          event (dwsl/update-layout-child [(cthi/id :fixed)]
                                          {:layout-item-absolute true})]
      (ths/run-store
       store done [event]
       (fn [new-state]
         (let [file'  (ths/get-file-from-state new-state)
               frame  (cths/get-shape file' :frame)]
           (t/is (= :auto (:layout-item-h-sizing frame)))))))))

(defn- check-child-back-in-copy-grid
  "Takes the first child of a grid copy out of the grid and back with the
  events `out` and `in`: the copy has again the cells of its main."
  [out in]
  (t/async
    done
    (let [file  (-> (cthf/sample-file :file1)
                    (ctho/add-grid-frame :main-root)
                    (ctho/add-rect :main-a :parent-label :main-root)
                    (ctho/add-rect :main-b :parent-label :main-root)
                    (ctho/place-in-grid-columns :main-root 2 {1 :main-a 2 :main-b})
                    (cthc/make-component :grid :main-root)
                    (cthc/instantiate-component :grid :copy :children-labels [:copy-a :copy-b]))
          store (ths/setup-store file)
          cells (fn [file label]
                  (->> (:layout-grid-cells (cths/get-shape file label))
                       (vals)
                       (sort-by :column)
                       (mapv (juxt :column :position (comp count :shapes)))))]
      (ths/run-store
       store done [(out) (in)]
       (fn [new-state]
         (let [file' (ths/get-file-from-state new-state)
               copy  (cths/get-shape file' :copy)]
           (t/is (= [[1 :auto 1] [2 :auto 1]] (cells file' :main-root) (cells file' :copy)))
           (t/is (= [(cthi/id :copy-b)] (:shapes (ctl/cell-by-row-column copy 1 2))))
           (t/is (not (contains? (:touched copy) :layout-grid-cells)))))))))

(t/deftest update-layout-child-back-from-absolute-restores-the-cells-of-a-copy
  (check-child-back-in-copy-grid
   #(dwsl/update-layout-child [(cthi/id :copy-a)] {:layout-item-absolute true})
   #(dwsl/update-layout-child [(cthi/id :copy-a)] {:layout-item-absolute false})))

(t/deftest showing-a-hidden-child-restores-the-cells-of-a-copy
  (check-child-back-in-copy-grid
   #(dwsh/update-shapes [(cthi/id :copy-a)] (fn [shape] (assoc shape :hidden true)))
   #(dwsh/update-shapes [(cthi/id :copy-a)] (fn [shape] (assoc shape :hidden false)))))

(defn- setup-hug-grid-file
  "A grid board hugging its width, with one fix child. `extra-attrs` are
  merged into the board."
  [extra-attrs]
  (-> (cthf/sample-file :file1)
      (ctho/add-frame :frame
                      (merge {:x 0 :y 0 :width 80 :height 80
                              :layout :grid
                              :layout-grid-dir :row
                              :layout-grid-rows [{:type :flex :value 1}]
                              :layout-grid-columns [{:type :flex :value 1}]
                              :layout-grid-cells {}
                              :layout-item-h-sizing :auto
                              :layout-item-v-sizing :fix}
                             extra-attrs))
      (cths/add-sample-shape :child
                             :type :rect
                             :parent-label :frame
                             :width 80 :height 80
                             :layout-item-h-sizing :fix
                             :layout-item-v-sizing :fix)))

(defn- check-grid-child-fill
  [file]
  (t/async
    done
    (let [store (ths/setup-store file)
          event (dwsl/update-layout-child [(cthi/id :child)]
                                          {:layout-item-h-sizing :fill})]
      (ths/run-store
       store done [event]
       (fn [new-state]
         (let [file' (ths/get-file-from-state new-state)]
           (t/is (= :fix (:layout-item-h-sizing (cths/get-shape file' :frame)))
                 "the grid stops hugging")
           (t/is (= :fill (:layout-item-h-sizing (cths/get-shape file' :child)))
                 "the child keeps its fill")))))))

(t/deftest update-layout-child-fill-fixes-a-hug-grid
  (check-grid-child-fill (setup-hug-grid-file {})))

(t/deftest update-layout-child-fill-fixes-a-hug-grid-with-leftover-flex-direction
  (check-grid-child-fill (setup-hug-grid-file {:layout-flex-dir :column})))

(defn- capture-commits
  [store commits]
  (->> (ptk/input-stream store)
       (rx/filter dch/commit?)
       (rx/subs! #(swap! commits conj @%))))

(t/deftest ^:async a-reflow-marker-alone-does-not-recompute-geometry
  (let [file    (-> (cthf/sample-file :file1)
                    (ctho/add-frame :board :x 100 :y 100 :width 0.01 :height 0.01))
        store   (ths/setup-store file {:renderer :svg})
        board   (cthi/id :board)
        commits (atom [])
        sub     (capture-commits store commits)]
    (try
      (ptk/emit! store (dwsl/initialize-shape-layout)
                 (ptk/data-event :layout/update {:ids [board]}))
      (t/is (contains? (wrf/pending) board))
      (await (async/wait-for #(not (contains? (wrf/pending) board)) "the board reflow completes"))
      (t/is (empty? @commits) "reflow without geometry does not create redo")
      (t/is (= (cths/get-shape file :board)
               (cths/get-shape (ths/get-file-from-state @store) :board)))
      (finally
        (ptk/emit! store (dwsl/finalize-shape-layout))
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async hiding-a-shape-routes-layout-from-the-admitted-edit
  (let [store    (ths/setup-store (setup-nested-fill-file) {:renderer :svg})
        page-id  (:current-page-id @store)
        child-id (cthi/id :child)
        group    (uuid/next)
        seen     (atom [])
        sub      (->> (ptk/input-stream store)
                      (rx/filter #(or (dch/commit? %) (ptk/type? :layout/update %)))
                      (rx/subs! #(swap! seen conj [(ptk/type %) @%])))]
    (try
      (ptk/emit! store (dwsh/update-shapes [child-id] #(assoc % :hidden true)
                                           {:undo-group group :revision-undo-group nil}))
      (await (async/wait-for-store store #(= 2 (count @seen)) "the admitted edit and its layout signal"))
      (let [[[commit-kind commit] [layout-kind layout]] @seen]
        (t/is (= ::dch/commit commit-kind))
        (t/is (= :layout/update layout-kind))
        (t/is (= [child-id] (:ids layout)))
        (t/is (= page-id (:page-id layout)))
        (t/is (= (:file-id commit) (:file-id layout)))
        (t/is (= (::dch/context commit) (::dch/derived-from layout)))
        (t/is (= group (::dch/undo-origin layout)))
        (t/is (contains? layout :revision-undo-group))
        (t/is (nil? (:revision-undo-group layout))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(defn- ^:async check-layout-revision
  [renderer first-group second-group expected-group]
  (let [file     (setup-nested-fill-file)
        store    (ths/setup-store file {:renderer renderer})
        board-id (cthi/id :frame)
        child-id (cthi/id :child)
        commits  (atom [])
        sub      (capture-commits store commits)]
    (ptk/emit! store (dwsl/initialize-shape-layout))
    (try
      (ptk/emit! store
                 (ptk/data-event :layout/update {:ids [board-id] :undo-group first-group})
                 (ptk/data-event :layout/update {:ids [board-id] :undo-group second-group}))
      (await (async/wait-for-store store #(seq @commits) "the reflow commit"))
      (let [[commit :as committed] @commits]
        (t/is (= 1 (count committed)))
        (t/is (seq (:redo-changes commit)))
        (t/is (= #{:derived/reflow} (:revision-tags commit)))
        (t/is (contains? commit :revision-undo-group))
        (t/is (= expected-group (:revision-undo-group commit)))
        (t/is (not= first-group (:undo-group commit)) "provenance does not reassign local undo"))
      (ptk/emit! store (dwsh/update-shapes [child-id] #(assoc % :name "Direct edit")))
      (await (async/wait-for-store store #(= 2 (count @commits)) "the direct edit"))
      (t/is (empty? (:revision-tags (peek @commits))))
      (finally
        (ptk/emit! store (dwsl/finalize-shape-layout))
        (rx/dispose! sub)))))

(t/deftest ^:async cljs-reflow-preserves-a-single-causal-group
  (let [group (uuid/next)]
    (await (check-layout-revision :svg group group group))))

(t/deftest ^:async a-layout-batch-does-not-choose-between-two-causal-groups
  (await (check-layout-revision :svg (uuid/next) (uuid/next) nil)))

(t/deftest ^:async wasm-reflow-tags-the-committed-renderer-delta
  (thw/setup-wasm-mocks!)
  (try
    (set! wasm.api/propagate-modifiers
          (fn [_entries _snap-pixel? _snap-ignore-axis]
            [[(cthi/id :child) (gmt/translate-matrix (gpt/point 12 0))]]))
    (let [group (uuid/next)]
      (await (check-layout-revision :wasm group group group)))
    (finally
      (thw/teardown-wasm-mocks!))))

(t/deftest ^:async wasm-uses-layout-for-a-translation-of-a-flex-child
  (let [file  (setup-nested-fill-file)
        store (ths/setup-store file {:renderer :wasm})
        child (cthi/id :child)
        x     (:x (cths/get-shape file :child))
        tree  (dwm/create-modif-tree [child] (ctm/move-modifiers (gpt/point 12 0)))]
    (thw/setup-wasm-mocks!)
    (try
      (await
       (mock/with-mocks*
         {wasm.api/propagate-modifiers
          (mock/stub (fn [_entries _snap-pixel? _snap-ignore-axis]
                       [[child (gmt/translate-matrix (gpt/point 4 0))]]))}
         (ptk/emit! store (dwm/apply-wasm-modifiers tree :ignore-snap-pixel true))
         (await (async/wait-for-store store
                                      #(not= x (:x (cths/get-shape (ths/get-file-from-state @store) :child)))
                                      "the layout result"))
         (t/is (= (+ x 4) (:x (cths/get-shape (ths/get-file-from-state @store) :child))))))
      (finally
        (rx/dispose! store)
        (thw/teardown-wasm-mocks!)))))

(defn- ^:async check-layout-child-signal
  [revision-group]
  (let [store (ths/setup-store (setup-nested-fill-file))
        id    (cthi/id :child)
        local (uuid/next)
        seen  (atom [])
        sub   (->> (ptk/input-stream store)
                   (rx/filter (ptk/type? :layout/update))
                   (rx/subs! #(swap! seen conj @%)))]
    (try
      ;; Token propagation goes through the shape buffer; only the explicit
      ;; layout signal is emitted here.
      (ptk/emit! store
                 (dwsh/update-shapes-buffer-start {:undo-group local})
                 (dwsl/update-layout-child [id] {:layout-item-margin {:m1 8}}
                                           {:undo-group local
                                            :revision-undo-group revision-group}))
      (await (async/wait-for-store store #(seq @seen) "the layout child signal"))
      (t/is (= [{:ids [id] :revision-undo-group revision-group}] @seen))
      (ptk/emit! store (dwsh/update-shapes-buffer-stop))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async a-layout-child-signal-keeps-the-declared-revision-group
  (await (check-layout-child-signal (uuid/next))))

(t/deftest ^:async a-layout-child-signal-keeps-explicitly-unknown-provenance
  (await (check-layout-child-signal nil)))

(defn- setup-two-boards-file
  [moved grouped]
  (let [file (cthf/sample-file :file1 :page-label :page1)
        add-board (fn [file board child x]
                    (let [group (when (and grouped (= child :child-a)) :group-a)
                          left  (+ x (if (contains? moved child) 20 8))]
                      (-> (ctho/add-frame file board
                                          (assoc cls/initial-flex-layout
                                                 :x x :y 0 :width 100 :height 60
                                                 :layout-padding {:p1 8 :p2 8 :p3 8 :p4 8}))
                          (cond-> group
                            (ctho/add-group group :parent-label board :x left :y 8 :width 24 :height 16))
                          (cths/add-sample-shape child :type :rect :parent-label (or group board)
                                                 :x left :y 8 :width 24 :height 16))))]
    (-> file
        (add-board :board-a :child-a 0)
        (add-board :board-b :child-b 200)
        (cths/add-sample-shape :outside :type :rect :x 400 :y 0 :width 24 :height 16))))

(defn- ^:async check-reflow-batch
  [{:keys [renderer moved expected requests buffered off-page grouped prepare-file worker-ask]
    :or {renderer :svg prepare-file identity}}]
  (let [file     (prepare-file (setup-two-boards-file moved grouped))
        page-id  (cthf/current-page-id file)
        file     (cond-> file off-page (cthf/add-sample-page :other-page))
        current  (if off-page (cthi/id :other-page) page-id)
        group-a  (uuid/next)
        group-b  (uuid/next)
        local    (uuid/next)
        groups   {:a group-a :b group-b nil nil}
        wasm     (and (= renderer :wasm) (not off-page))
        calls    (atom [])
        signals  (or requests [[[:board-a] :a] [[:board-b] :b]])
        layouts  (mapv (fn [[ids group]]
                         (ptk/data-event :layout/update
                                         {:ids (mapv cthi/id ids)
                                          :page-id page-id
                                          :undo-group local
                                          :revision-undo-group (get groups group)}))
                       signals)]
    (when wasm
      (thw/setup-wasm-mocks!)
      (set! wasm.api/propagate-modifiers
            (fn [entries _ _]
              (swap! calls conj (into #{} (map first) entries))
              (mapv (fn [id]
                      [(cthi/id id) (gmt/translate-matrix (gpt/point -12 0))])
                    moved))))
    (try
      (await
       (thp/with-persistence
         (^:async fn [{:keys [file-id store requests requests$]}]
           (let [commits (atom [])
                 sub     (capture-commits store commits)
                 changes-path [::dwsh/update-shapes-buffer-changes page-id :redo-changes]
                 outside (cthi/id :outside)
                 buffered-group (get groups buffered)]
             (when worker-ask
               (set! mw/ask! worker-ask))
             (try
               (ptk/emit! store
                          #(-> %
                               (assoc :current-page-id current)
                               (assoc-in [:profile :props :renderer] renderer)
                               (assoc-in [:files file-id :data] (:data file)))
                          (features/initialize #{})
                          (dwsl/initialize-shape-layout))
               (when buffered
                 (ptk/emit! store
                            (dwsh/update-shapes-buffer-start {:undo-group local})
                            (dwsh/update-shapes [outside] #(assoc % :name "Earlier edit")
                                                {:page-id page-id :revision-undo-group buffered-group
                                                 :revision-tags #{:derived/tokens}}))
                 (await (async/wait-for-store store #(seq (get-in @store changes-path))
                                              "the earlier buffered edit")))
               (apply ptk/emit! store layouts)
               (if buffered
                 (do
                   (await (async/wait-for-store store #(some (comp #{(cthi/id :child-a)} :id)
                                                             (get-in @store changes-path))
                                                "the reflow redo in the buffer"))
                   (ptk/emit! store (dwsh/update-shapes-buffer-stop)))
                 (await (async/->promise (wrf/settled nil))))
               (await (async/settle))
               (if (seq moved)
                 (do
                   (await (async/wait-for-store store #(seq @commits) "the reflow commit"))
                   (let [[commit :as all] @commits
                         redo             (:redo-changes commit)
                         ids              (into #{} (keep :id) redo)
                         expected-ids     (cond-> (into #{} (map cthi/id) moved)
                                            buffered (conj outside)
                                            grouped (conj (cthi/id :group-a)))
                         sent-commits     #(into [] (comp (filter (fn [[cmd _]] (= cmd :update-file-v2)))
                                                          (mapcat (comp :commits second))) @requests)]
                     (t/is (= 1 (count all)))
                     (t/is (= expected-ids ids))
                     (t/is (contains? commit :revision-undo-group))
                     (t/is (= (get groups expected) (:revision-undo-group commit)))
                     (t/is (not (contains? commit ::dwsh/resolve-revision-group)))
                     (t/is (if buffered (= local (:undo-group commit))
                               (not= local (:undo-group commit))))
                     (ptk/emit! store ::dps/force-persist)
                     (await (async/wait-for #(seq (sent-commits)) "the reflow save" {:signal requests$}))
                     (let [[sent :as all] (sent-commits)]
                       (t/is (= 1 (count all)))
                       (t/is (= redo (:changes sent)))
                       (t/is (= (get groups expected) (:undo-group sent)))
                       (t/is (= (cond-> #{:derived/reflow} buffered (conj :derived/tokens))
                                (set (:tags sent))))
                       (t/is (= #{:commit-id :base-revn :undo-group :tags :changes}
                                (set (keys sent)))))))
                 (t/is (empty? @commits)))
               (when wasm
                 (t/is (= [(into #{} (map cthi/id) (mapcat first signals))]
                          @calls)))
               (finally
                 (ptk/emit! store (dwsl/finalize-shape-layout))
                 (rx/dispose! sub)))))
         (fn [_ params] (rx/of (thp/save-response (:revn params) (:vern params))))))
      (finally
        (when wasm (thw/teardown-wasm-mocks!))))))

(t/deftest ^:async cljs-reflow-ignores-the-group-of-an-independent-board-with-no-redo
  (await (check-reflow-batch {:moved #{:child-a} :expected :a})))

(t/deftest ^:async wasm-reflow-ignores-the-group-of-an-independent-board-with-no-redo
  (await (check-reflow-batch {:renderer :wasm :moved #{:child-a} :expected :a})))

(defn- ^:async check-worker-reflow
  [{:keys [moved] :as options}]
  (let [asks (atom [])
        ask  (mock/stub
              (fn [message]
                (if (= :layout/propagate-modifiers (:cmd message))
                  (do
                    (swap! asks conj message)
                    (rx/of {:transforms
                            (into {} (map (fn [id]
                                            [(cthi/id id) (gmt/translate-matrix (gpt/point -12 0))]))
                                  moved)}))
                  (rx/empty))))]
    (await
     (mock/with-mocks*
       {mw/instance (js-obj)
        mw/ask! ask}
       (await (check-reflow-batch (assoc options :renderer :wasm :off-page true
                                         :worker-ask ask)))
       (t/is (seq @asks) "other-page reflow asks the worker")
       (t/is (every? #(= :layout/propagate-modifiers (:cmd %)) @asks))))))

(t/deftest ^:async worker-reflow-ignores-an-unchanged-board
  (await (check-worker-reflow {:moved #{:child-a} :expected :a})))

(t/deftest ^:async worker-reflow-does-not-choose-between-changing-boards
  (await (check-worker-reflow {:moved #{:child-a :child-b}})))

(t/deftest ^:async worker-reflow-keeps-a-shared-group
  (await (check-worker-reflow {:moved #{:child-a :child-b} :expected :a
                               :requests [[[:board-a] :a] [[:board-b] :a]]})))

(t/deftest ^:async worker-reflow-keeps-unknown-provenance
  (await (check-worker-reflow {:moved #{:child-a}
                               :requests [[[:board-a] nil] [[:board-b] :b]]})))

(t/deftest ^:async buffered-worker-reflow-combines-earlier-provenance
  (await (check-worker-reflow {:moved #{:child-a} :buffered :b})))

(t/deftest ^:async buffered-worker-reflow-keeps-a-shared-group
  (await (check-worker-reflow {:moved #{:child-a} :buffered :a :expected :a})))

(t/deftest ^:async cljs-reflow-does-not-choose-between-two-boards-that-both-change
  (await (check-reflow-batch {:moved #{:child-a :child-b}})))

(t/deftest ^:async wasm-reflow-does-not-choose-between-two-boards-that-both-change
  (await (check-reflow-batch {:renderer :wasm :moved #{:child-a :child-b}})))

(t/deftest ^:async reflow-keeps-the-shared-group-when-two-boards-change
  (await (check-reflow-batch {:moved #{:child-a :child-b} :expected :a
                              :requests [[[:board-a] :a] [[:board-b] :a]]})))

(t/deftest ^:async reflow-does-not-assign-a-group-to-redo-with-explicitly-unknown-provenance
  (await (check-reflow-batch {:moved #{:child-a}
                              :requests [[[:board-a] nil] [[:board-b] :b]]})))

(t/deftest ^:async reflow-ignores-an-independently-unchanged-board-with-unknown-provenance
  (await (check-reflow-batch {:moved #{:child-a} :expected :a
                              :requests [[[:board-a] :a] [[:board-b] nil]]})))

(t/deftest ^:async reflow-does-not-choose-between-conflicting-signals-for-one-board
  (await (check-reflow-batch {:moved #{:child-a}
                              :requests [[[:board-a :board-b] :a] [[:board-a] :b]]})))

(t/deftest ^:async reflow-does-not-narrow-a-batch-with-a-nested-request
  (await (check-reflow-batch {:moved #{:child-a}
                              :requests [[[:board-a] :a] [[:child-a] :b]]})))

(t/deftest ^:async reflow-does-not-attribute-redo-outside-the-requested-boards
  (await (check-reflow-batch {:renderer :wasm :moved #{:child-a :outside}})))

(defn- add-cross-board-child-link
  [file parent]
  ;; Leave the child's declared parent unchanged to model a damaged hierarchy.
  (update-in file [:data :pages-index (cthf/current-page-id file) :objects
                   (cthi/id parent) :shapes]
             (fnil conj []) (cthi/id :child-a)))

(t/deftest ^:async reflow-does-not-attribute-a-child-listed-by-both-boards
  (await (check-reflow-batch {:renderer :wasm :moved #{:child-a}
                              :prepare-file #(add-cross-board-child-link % :board-b)})))

(t/deftest ^:async reflow-does-not-attribute-a-child-linked-from-a-nested-container
  (await (check-reflow-batch {:renderer :wasm :moved #{:child-a}
                              :prepare-file #(-> %
                                                 (ctho/add-group :group-b :parent-label :board-b)
                                                 (add-cross-board-child-link :group-b))})))

(defn- add-many-board-children
  [file]
  (let [objects-path [:data :pages-index (cthf/current-page-id file) :objects]
        board-id     (cthi/id :board-b)
        child        (get-in file (conj objects-path (cthi/id :child-b)))
        ids          (vec (repeatedly 2048 uuid/next))]
    ;; Clone the leaf fixture in one change to exercise the proof's work limit.
    (update-in file objects-path
               #(-> (into % (map (fn [id] [id (assoc child :id id)])) ids)
                    (update-in [board-id :shapes] into ids)))))

(t/deftest ^:async reflow-keeps-provenance-unknown-when-the-hierarchy-exceeds-the-proof-budget
  (await (check-reflow-batch {:renderer :wasm :moved #{:child-a}
                              :prepare-file add-many-board-children})))

(t/deftest ^:async reflow-without-redo-does-not-save
  (await (check-reflow-batch {:renderer :wasm :moved #{}})))

(t/deftest ^:async buffered-reflow-uses-its-own-redo-suffix
  (await (check-reflow-batch {:moved #{:child-a} :buffered :a :expected :a})))

(t/deftest ^:async buffered-reflow-still-combines-its-group-with-earlier-edits
  (await (check-reflow-batch {:moved #{:child-a} :buffered :b})))

(t/deftest ^:async buffered-reflow-attributes-the-parent-resize-to-the-same-board
  (await (check-reflow-batch {:renderer :wasm :moved #{:child-a} :grouped true
                              :buffered :a :expected :a})))

(t/deftest ^:async a-shape-buffer-keeps-tags-only-from-redo-on-each-page
  (let [file     (-> (setup-nested-fill-file)
                     (cthf/add-sample-page :other-page)
                     (cths/add-sample-shape :other :type :rect)
                     (cthf/switch-to-page :page1))
        store    (ths/setup-store file {:renderer :svg})
        page-id  (cthf/current-page-id file)
        other-id (cthi/id :other-page)
        child-id (cthi/id :child)
        commits  (atom [])
        group    (uuid/next)
        sub      (capture-commits store commits)]
    (try
      (ptk/emit! store
                 (dwsh/update-shapes-buffer-start {:undo-group group})
                 (dwsh/update-shapes [child-id] #(assoc % :name "First")
                                     {:revision-undo-group group})
                 (dwsh/update-shapes [child-id] #(assoc % :name "Second")
                                     {:revision-tags #{:derived/tokens} :revision-undo-group group})
                 (dwsh/update-shapes [child-id] #(assoc % :name "Third")
                                     {:revision-tags #{:derived/reflow} :revision-undo-group group})
                 (dwsh/update-shapes [child-id] identity
                                     {:revision-tags #{:derived/text-resize} :revision-undo-group (uuid/next)})
                 (dwsh/update-shapes [(cthi/id :other)] #(assoc % :name "Other page") {:page-id other-id})
                 (dwsh/update-shapes-buffer-stop))
      (await (async/wait-for-store store #(= 2 (count @commits)) "the two buffered commits"))
      (let [by-page (into {} (map (juxt #(get-in % [:redo-changes 0 :page-id]) identity)) @commits)]
        (t/is (= #{:derived/tokens :derived/reflow} (:revision-tags (get by-page page-id))))
        (t/is (= group (:revision-undo-group (get by-page page-id))))
        (t/is (= group (:undo-group (get by-page page-id))))
        (t/is (empty? (:revision-tags (get by-page other-id)))))
      (ptk/emit! store
                 (dwsh/update-shapes-buffer-start)
                 (dwsh/update-shapes [child-id] #(assoc % :name "Next buffer"))
                 (dwsh/update-shapes-buffer-stop))
      (await (async/wait-for-store store #(= 3 (count @commits)) "the next buffered commit"))
      (t/is (empty? (:revision-tags (peek @commits))))
      (finally
        (rx/dispose! sub)))))
