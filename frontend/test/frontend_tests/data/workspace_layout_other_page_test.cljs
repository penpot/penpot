;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-layout-other-page-test
  "Regression tests for #13015 other-page layout.

  With render-wasm/v1, other-page `:layout/update` goes through the worker
  WASM path only (no CLJS `apply-modifiers` fallback). Without a worker the
  shapes stay unchanged. The SVG renderer still lays out other pages via
  CLJS `apply-modifiers`. Layout tokens applied to shapes on another page
  reach it through the same update."
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.tokens.application :as dwta]
   [app.main.worker :as mw]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (thw/setup-wasm-mocks!)
             (wrf/reset-pending!))
   :after  (fn []
             (thw/teardown-wasm-mocks!)
             (wrf/reset-pending!))})

(defn- setup-file
  []
  (-> (cthf/sample-file :file1 :page-label :page-a)
      (cthf/add-sample-page :page-b)
      (ctho/add-frame :board
                      :x 0 :y 0 :width 500 :height 300
                      :layout :flex
                      :layout-flex-dir :column
                      :layout-align-items :start
                      :layout-padding-type :multiple
                      :layout-padding {:p1 50 :p2 50 :p3 50 :p4 50})
      (cths/add-sample-shape :child
                             :type :rect
                             :parent-label :board
                             :x 50 :y 50 :width 100 :height 20
                             :layout-item-h-sizing :fill)
      (cthf/switch-to-page :page-a)))

(t/deftest layout-update-on-another-page-svg-resizes-fill-children
  (t/async
    done
    (let [file  (setup-file)
          store (ths/setup-store file {:renderer :svg})
          event (#'dwsl/update-layout-positions {:page-id (cthi/id :page-b)
                                                 :ids [(cthi/id :board)]})]
      (ths/run-store
       store done [event]
       (fn [new-state]
         (let [file' (ths/get-file-from-state new-state)
               child (cths/get-shape file' :child :page-label :page-b)]
           (t/is (= 400 (:width child))
                 "svg other-page layout fills to board width minus padding")))))))

(t/deftest layout-update-on-another-page-wasm-without-worker-skips-cljs
  (t/async
    done
    (let [file  (setup-file)
          store (ths/setup-store file)
          event (#'dwsl/update-layout-positions {:page-id (cthi/id :page-b)
                                                 :ids [(cthi/id :board)]})]
      (ths/run-store
       store done [event]
       (fn [new-state]
         (let [file' (ths/get-file-from-state new-state)
               child (cths/get-shape file' :child :page-label :page-b)]
           (t/is (= 100 (:width child))
                 "wasm other-page layout does not fall back to CLJS without a worker")
           (t/is (zero? (thw/call-count :propagate-modifiers))
                 "the live WASM module must not lay out another page")))))))

(t/deftest layout-update-on-another-page-commits-worker-transforms
  (t/async
    done
    (let [file     (setup-file)
          store    (ths/setup-store file)
          event    (#'dwsl/update-layout-positions {:page-id (cthi/id :page-b)
                                                    :ids [(cthi/id :board)]})
          child-id (cthi/id :child)
          ;; Scale the fill child from width 100 @ x=50 to width 400 @ x=50.
          child-mtx (gmt/matrix 4 0 0 1 -150 0)
          asks     (atom [])
          ask!     (mock/stub
                    (fn [message]
                      (swap! asks conj message)
                      (rx/of {:transforms {child-id child-mtx}})))]
      (mock/with-mocks
        {mw/instance (js-obj)
         mw/ask! ask!}
        (fn [inner-done]
          (ths/run-store
           store inner-done [event]
           (fn [new-state]
             (let [file' (ths/get-file-from-state new-state)
                   child (cths/get-shape file' :child :page-label :page-b)
                   layout-asks (filterv #(= :layout/propagate-modifiers (:cmd %))
                                        @asks)]
               (t/is (= 400 (:width child))
                     "worker transforms are committed into the other page")
               (t/is (zero? (thw/call-count :propagate-modifiers))
                     "the live WASM module must not lay out another page")
               (t/is (seq layout-asks)
                     "other-page layout asks the worker")
               (t/is (contains? (:objects (first layout-asks)) (cthi/id :board))
                     "worker receives the other page's objects")))))
        done))))

(defn- bump-page-objects
  "Returns an update event that replaces the page objects map so
  `identical?` against a prior snapshot fails."
  [page-id]
  (ptk/reify ::bump-page-objects
    ptk/UpdateEvent
    (update [_ state]
      (let [file-id (:current-file-id state)]
        (update-in state [:files file-id :data :pages-index page-id :objects]
                   #(into {} %))))))

(t/deftest layout-retry-keeps-layout-worker-pending
  (t/async
    done
    (let [file      (setup-file)
          store     (ths/setup-store file)
          page-id   (cthi/id :page-b)
          event     (#'dwsl/update-layout-positions {:page-id page-id
                                                     :ids [(cthi/id :board)]})
          child-id  (cthi/id :child)
          child-mtx (gmt/matrix 4 0 0 1 -150 0)
          asks      (atom 0)
          pending-on-retry (atom false)
          ask! (mock/stub
                (fn [_message]
                  (let [n (swap! asks inc)]
                    (when (= 1 n)
                      ;; Force the first commit to see a new objects map.
                      (ptk/emit! store (bump-page-objects page-id)))
                    (when (> n 1)
                      (swap! pending-on-retry #(or % (wrf/layout-worker-pending?))))
                    (rx/of {:transforms {child-id child-mtx}}))))]
      (mock/with-mocks
        {mw/instance (js-obj)
         mw/ask! ask!}
        (fn [inner-done]
          (ths/run-store
           store inner-done [event]
           (fn [new-state]
             (let [file' (ths/get-file-from-state new-state)
                   child (cths/get-shape file' :child :page-label :page-b)]
               (t/is (>= @asks 2)
                     "stale objects trigger at least one retry ask")
               (t/is (true? @pending-on-retry)
                     "retry holds :layout-worker pending until the ask returns")
               (t/is (= 400 (:width child))
                     "the retried transforms are committed")))))
        done))))

(defn- worker-layout-event
  "An other-page layout update that owns an open `:layout-worker` task."
  []
  (let [board-id (cthi/id :board)]
    (#'dwsl/update-layout-positions
     {:page-id      (cthi/id :page-b)
      :ids          [board-id]
      :reflow-tasks [(wrf/start! :layout-worker [board-id])]})))

(defn- capture-pending
  [result]
  (ptk/reify ::capture-pending
    ptk/EffectEvent
    (effect [_ _ _]
      (reset! result (wrf/layout-worker-pending?)))))

(defn- child-width
  [state]
  (-> (ths/get-file-from-state state)
      (cths/get-shape :child :page-label :page-b)
      :width))

(def ^:private child-mtx
  ;; Scales the fill child from width 100 @ x=50 to width 400 @ x=50.
  (gmt/matrix 4 0 0 1 -150 0))

(t/deftest layout-worker-task-closes-when-sending-to-the-worker-throws
  (t/async
    done
    (let [store (ths/setup-store (setup-file))
          event (worker-layout-event)
          ask!  (mock/stub (fn [_] (throw (js/Error. "encode failed"))))]
      (mock/with-mocks
        {mw/instance (js-obj)
         mw/ask! ask!}
        (fn [inner-done]
          (ths/run-store
           store inner-done [event]
           (fn [new-state]
             (t/is (false? (wrf/layout-worker-pending?))
                   "a throw while asking the worker does not hold saves")
             (t/is (= 100 (child-width new-state))
                   "the layout is skipped"))))
        done))))

(t/deftest layout-worker-task-closes-when-the-buffer-commits-before-the-reply
  (t/async
    done
    (let [store    (ths/setup-store (setup-file))
          child-id (cthi/id :child)
          board-id (cthi/id :board)
          event    (worker-layout-event)
          ask!     (mock/stub
                    (fn [_]
                      ;; Token propagation commits while the worker works.
                      (ptk/emit! store
                                 (dwsh/update-shapes [board-id]
                                                     #(assoc % :name "renamed")
                                                     {:page-id (cthi/id :page-b)})
                                 (dwsh/update-shapes-buffer-stop))
                      (rx/of {:transforms {child-id child-mtx}})))]
      (mock/with-mocks
        {mw/instance (js-obj)
         mw/ask! ask!}
        (fn [inner-done]
          (ths/run-store
           store inner-done [(dwsh/update-shapes-buffer-start) event]
           (fn [new-state]
             (t/is (= "renamed"
                      (-> (ths/get-file-from-state new-state)
                          (cths/get-shape :board :page-label :page-b)
                          :name))
                   "the buffer committed before the reply")
             (t/is (false? (wrf/layout-worker-pending?))
                   "no wait for a buffer commit that already happened")
             (t/is (= 400 (child-width new-state))
                   "the worker transforms are committed"))))
        done))))

(t/deftest layout-worker-task-waits-for-an-open-buffer-to-commit
  (t/async
    done
    (let [store     (ths/setup-store (setup-file))
          child-id  (cthi/id :child)
          event     (worker-layout-event)
          in-buffer (atom nil)
          ask!      (mock/stub
                     (fn [_]
                       (rx/of {:transforms {child-id child-mtx}})))]
      (mock/with-mocks
        {mw/instance (js-obj)
         mw/ask! ask!}
        (fn [inner-done]
          (ths/run-store
           store inner-done [(dwsh/update-shapes-buffer-start)
                             event
                             (capture-pending in-buffer)
                             (dwsh/update-shapes-buffer-stop)]
           (fn [new-state]
             (t/is (true? @in-buffer)
                   "saves stay held while the commit sits in the buffer")
             (t/is (false? (wrf/layout-worker-pending?))
                   "the task closes once the buffer commits")
             (t/is (= 400 (child-width new-state))
                   "the buffered transforms are committed"))))
        done))))

;; ---- Layout tokens on another page

(defn- ^:async check-token-on-page-b
  "Applies the layout token value of `make-event` to page B while page A
  is open, and waits until `laid-out?` holds for page B's child.
  `make-event` runs once the file is built, so the ids it reads are its
  shapes."
  [make-event laid-out? msg]
  (let [store (ths/setup-store (setup-file) {:renderer :svg})
        child #(-> (ths/get-file-from-state @store)
                   (cths/get-shape :child :page-label :page-b))]
    (ptk/emit! store (dwsl/initialize-shape-layout))
    (ptk/emit! store (make-event))
    (await (async/wait-for-store store #(laid-out? (child)) msg))
    (ptk/emit! store (dwsl/finalize-shape-layout))
    (rx/dispose! store)))

(t/deftest ^:async margin-token-on-another-page-moves-the-child
  (await (check-token-on-page-b
          #(dwta/update-layout-item-margin 10 #{(cthi/id :child)} #{:m1}
                                           (cthi/id :page-b))
          #(and (= 10 (get-in % [:layout-item-margin :m1]))
                (= 60 (:y %)))
          "the child takes the margin and moves below it")))

(t/deftest ^:async padding-token-on-another-page-moves-the-child
  (await (check-token-on-page-b
          #(dwta/update-layout-padding 70 #{(cthi/id :board)} #{:p1}
                                       (cthi/id :page-b))
          #(= 70 (:y %))
          "the child moves below the new padding")))

(t/deftest ^:async sizing-token-on-another-page-resizes-the-child
  (await (check-token-on-page-b
          #(dwta/update-layout-sizing-limits 200 #{(cthi/id :child)}
                                             #{:layout-item-max-w}
                                             (cthi/id :page-b))
          #(= 200 (:width %))
          "the fill child stops at its maximum width")))
