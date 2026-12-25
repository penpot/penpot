;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-nudge-test
  (:require
   [app.common.geom.point :as gpt]
   [app.common.geom.shapes :as gsh]
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.uuid :as uuid]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.transforms :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.refs :as refs]
   [app.main.snap :as snap]
   [app.main.store :as st]
   [app.main.streams :as ms]
   [app.main.worker :as mw]
   [app.util.dom :as dom]
   [app.util.keyboard :as kbd]
   [app.util.mouse :as mse]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(defn- with-workspace
  [renderer phase layout? f]
  (let [file      (cthf/sample-file :file :page-label :page)
        file      (if layout?
                    (-> file
                        (ctho/add-frame :board cls/initial-flex-layout)
                        (cths/add-sample-shape :shape :parent-label :board)
                        (cths/add-sample-shape :sibling :parent-label :board))
                    (cths/add-sample-shape file :shape))
        page-id   (cthi/id :page)
        file-id   (:id file)
        shape-id  (cthi/id :shape)
        opening   {:current-file-id file-id :workspace-load-id (uuid/next)}
        timer     (rx/subject)
        keyup     (rx/subject)
        tick      (rx/subject)
        effects   (atom [])
        store     (ptk/store {:state (cond-> (assoc opening
                                                    :current-page-id page-id
                                                    :permissions {:can-edit true}
                                                    :files {file-id (assoc file :vern 1 :revn 1)}
                                                    :features (when (= renderer :wasm) #{"render-wasm/v1"}))
                                       phase (assoc-in [:workspace-versions :restore]
                                                       {:opening opening :phase phase}))
                              :on-error #(t/is false (str %))})
        stream    (ptk/input-stream store)
        sub       (->> stream
                       (rx/filter #(contains? #{:app.main.data.workspace.guides/move-frame-guides
                                                :app.main.data.workspace.comments/move-frame-comment-threads
                                                :layout/update} (ptk/type %)))
                       (rx/subs! #(swap! effects conj (ptk/type %))))
        x         #(:x (get (dsh/lookup-page-objects @store) shape-id))
        children  #(:shapes (get (dsh/lookup-page-objects @store) (cthi/id :board)))
        replace   (fn [kind]
                    (ptk/emit! store
                               (fn [state]
                                 (-> (case kind
                                       :vern (assoc-in state [:files file-id :vern] 2)
                                       :opening (assoc state :workspace-load-id (uuid/next)))
                                     (update :workspace-versions dissoc :restore)
                                     (update-in [:files file-id :data :pages-index page-id :objects shape-id]
                                                #(gsh/absolute-move % {:x 100 :y (:y %)}))))))]
    (try
      (with-redefs [st/state store
                    mw/ask! (mock/stub (fn [_] (rx/empty)))
                    rx/timer (mock/stub (fn [_] (rx/take 1 timer)))
                    rx/delay (mock/stub (fn [_ source] (rx/delay-when (constantly keyup) source)))
                    rx/sample (mock/stub (fn [_ source] (rx/sample-when tick source)))]
        (ptk/emit! store (dps/initialize-persistence) (dws/select-shape shape-id false))
        (let [undo-sub (rx/subs! #(ptk/emit! store %) (dwu/watch-commits stream))]
          (try
            (f {:store store :shape-id shape-id :file-id file-id
                :x x :children children :effects effects :replace-base replace
                :move #(ptk/emit! store (dwt/move-selected (if layout? :left :right) false))
                :nudge #(ptk/emit! store (dwt/nudge-selected-shapes :right false))
                :sample #(rx/push! tick nil)
                :timeout #(rx/push! timer nil)
                :release #(do (ptk/emit! store (kbd/->KeyboardEvent :up "ArrowRight" false false false false false false nil))
                              (rx/push! keyup nil))})
            (finally (rx/dispose! undo-sub)))))
      (finally
        (ms/clear-transform-preview!)
        (rx/dispose! sub)
        (rx/dispose! store)))))

(defn- preview?
  [store]
  (or (seq (:workspace-modifiers @store))
      (seq @refs/workspace-wasm-modifiers)
      (some? (get-in @store [:workspace-local :transform]))))

(defn- assert-no-edit
  [{:keys [store file-id effects]}]
  (t/is (empty? (get-in @store [:workspace-undo :items])))
  (t/is (empty? (pcm/pending-commits (:persistence @store) file-id)))
  (t/is (empty? @effects) "No guide, comment or layout effects escape the gesture"))

(defn- check-blocked-nudge
  [renderer phase]
  (with-workspace
    renderer phase false
    (fn [{:keys [store shape-id x move nudge sample timeout replace-base] :as ctx}]
      (t/is (= [shape-id] (vec (dsh/lookup-selected @store))) "Selection still works")
      (move)
      (sample)
      (t/is (not (preview? store)) "The arrow key never starts a preview")
      (nudge)
      (sample)
      (t/is (not (preview? store)) "The nudge event also checks admission")
      (replace-base :vern)
      (timeout)
      (t/is (= 100 (x)))
      (t/is (not (preview? store)))
      (assert-no-edit ctx))))

(t/deftest svg-nudge-cannot-start-during-restore-drain
  (check-blocked-nudge :svg :draining))

(t/deftest wasm-nudge-cannot-start-during-restore-rpc
  (check-blocked-nudge :wasm :restoring))

(t/deftest svg-nudge-cannot-start-during-restore-read
  (check-blocked-nudge :svg :loading))

(defn- check-cancelled-nudge
  [renderer trigger]
  (with-workspace
    renderer nil false
    (fn [{:keys [store x move sample release replace-base] :as ctx}]
      (let [initial (x)]
        (move)
        (sample)
        (t/is (preview? store))
        (case trigger
          :restore (ptk/emit! store (ptk/data-event ::plk/cancel-gestures))
          :opening (replace-base :opening))
        (t/is (not (preview? store)) "Cancellation clears the preview before keyup")
        (release)
        (t/is (= (if (= trigger :restore) initial 100) (x)))
        (t/is (not (preview? store)))
        (assert-no-edit ctx)))))

(t/deftest restore-cancels-an-active-svg-nudge
  (check-cancelled-nudge :svg :restore))

(t/deftest restore-cancels-an-active-wasm-nudge
  (check-cancelled-nudge :wasm :restore))

(t/deftest a-new-opening-cancels-an-active-svg-nudge
  (check-cancelled-nudge :svg :opening))

(t/deftest a-new-opening-cancels-an-active-wasm-nudge
  (check-cancelled-nudge :wasm :opening))

(defn- check-normal-nudge
  [renderer]
  (with-workspace
    renderer nil false
    (fn [{:keys [store file-id x move sample release]}]
      (let [initial (x)]
        (move)
        (move)
        (sample)
        (t/is (= initial (x)) "The preview does not alter persisted geometry")
        (release)
        (t/is (= (+ initial 2) (x)))
        (t/is (= 1 (count (get-in @store [:workspace-undo :items]))))
        (t/is (= 1 (count (pcm/pending-commits (:persistence @store) file-id))))
        (t/is (not (preview? store)))))))

(t/deftest a-normal-svg-nudge-commits-the-full-movement
  (check-normal-nudge :svg))

(t/deftest a-normal-wasm-nudge-commits-the-full-movement
  (check-normal-nudge :wasm))

(t/deftest a-move-with-no-initial-pointer-cannot-drop-on-a-replaced-base
  (with-workspace
    :svg nil false
    (fn [{:keys [store x sample replace-base] :as ctx}]
      (let [position (rx/behavior-subject nil)]
        (with-redefs [ms/mouse-position position
                      ms/mouse-position-mod (rx/behavior-subject false)
                      ms/mouse-position-shift (rx/behavior-subject false)
                      ms/mouse-position-alt (rx/behavior-subject false)
                      dom/get-element-by-class (mock/stub (constantly nil))
                      snap/closest-snap-move (constantly (rx/empty))]
          (ptk/emit! store (dwt/start-move (gpt/point 0 0)))
          (sample)
          (t/is (empty? (:workspace-modifiers @store)) "there is no preview without a pointer")
          (rx/push! position (gpt/point 12 0))
          (sample)
          (t/is (seq (:workspace-modifiers @store)))
          (replace-base :vern)
          (ptk/emit! store (mse/->MouseEvent :up false false false false))
          (t/is (= 100 (x)))
          (t/is (not (preview? store)))
          (assert-no-edit ctx))))))

(t/deftest keyboard-layout-reorder-is-blocked-during-restore
  (with-workspace
    :svg :draining true
    (fn [{:keys [children move] :as ctx}]
      (let [before (children)]
        (move)
        (t/is (= before (children)))
        (assert-no-edit ctx)))))

(t/deftest keyboard-layout-reorder-works-outside-restore
  (with-workspace
    :svg nil true
    (fn [{:keys [store shape-id children]}]
      (let [before (children)]
        (ptk/emit! store (dwt/move-selected (if (= shape-id (first before)) :left :right) false))
        (t/is (= (vec (reverse before)) (children)))
        (t/is (= 1 (count (get-in @store [:workspace-undo :items]))))))))
