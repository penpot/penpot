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
  CLJS `apply-modifiers`."
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.modifiers :as ctm]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.workspace.groups :as dwg]
   [app.main.data.workspace.modifiers :as dwm]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.thumbnails :as dwt]
   [app.main.data.workspace.versions :as versions]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [okulary.core :as l]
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

(t/deftest ^:async layout-signals-with-distinct-local-actions-do-not-share-a-worker-batch
  (let [file   (setup-file)
        store  (ths/setup-store file)
        batch  (rx/subject)
        answer (rx/subject)
        asks   (atom [])
        buffer-time rx/buffer-time
        signal (fn [group]
                 (ptk/data-event :layout/update
                                 {:file-id (:id file) :page-id (cthi/id :page-b)
                                  :ids [(cthi/id :board)]
                                  ::dch/derived-from (dch/get-commit-context @store (:id file))
                                  ::dch/undo-origin group}))]
    (try
      (await
       (mock/with-mocks*
         {st/state store
          mw/instance (js-obj)
          mw/ask! (mock/stub (fn [message]
                               (when (= :layout/propagate-modifiers (:cmd message))
                                 (swap! asks conj message))
                               (rx/take 1 answer)))
          rx/buffer-time (mock/stub (fn [ms events]
                                      (if (= ms 100)
                                        (rx/buffer-until batch events)
                                        (buffer-time ms events))))}
         (ptk/emit! store (dwsl/initialize-shape-layout) (signal (uuid/next)) (signal (uuid/next)))
         (rx/push! batch :flush)
         (await (async/wait-for #(<= 2 (count @asks)) "the workers receive both layout batches"))
         (t/is (= 2 (count @asks)))
         (rx/push! answer {:transforms {}})
         (await (async/wait-for #(not (wrf/layout-worker-pending?)) "both layout tasks finish"))
         (t/is (not (wrf/layout-worker-pending?)))))
      (finally
        (ptk/emit! store (dwsl/finalize-shape-layout))
        (rx/dispose! store)))))

(t/deftest ^:async explicitly-owned-svg-layout-waits-outside-an-unrelated-shape-buffer
  (let [file      (setup-file)
        store     (ths/setup-store file {:renderer :svg})
        origin    (uuid/next)
        page-id   (cthi/id :page-b)
        child     (cthi/id :child)
        width     #(thp/shape-attr store (:id file) page-id child :width)
        committed (atom [])
        sub       (->> (ptk/input-stream store)
                       (rx/filter dch/commit?)
                       (rx/subs! #(swap! committed conj @%)))]
    (try
      (await
       (mock/with-mocks*
         {st/state store
          mw/ask! (mock/stub (fn [_] (rx/empty)))}
         (ptk/emit! store (dwsh/update-shapes-buffer-start)
                    (dwsh/update-shapes [(cthi/id :board)] #(assoc % :name "Independent") {:page-id page-id})
                    (#'dwsl/update-layout-positions
                     {:file-id (:id file) :page-id page-id
                      :updates [{:ids [(cthi/id :board)] ::dch/undo-origin origin
                                 ::dch/derived-from (dch/get-commit-context @store (:id file))}]}))
         (t/is (= 100 (width)))
         (t/is (empty? @committed))
         (ptk/emit! store (dwsh/update-shapes-buffer-stop))
         (await (async/wait-for-store store #(= 400 (width)) "layout runs after the other action's buffer"))
         (t/is (= [nil origin] (mapv ::dch/undo-origin @committed)))
         (t/is (= origin (:undo-group (peek @committed))))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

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
                                                     :ids [(cthi/id :board)]
                                                     :reflow-tasks [(wrf/start! :layout-worker [(cthi/id :board)])]})
          child-id  (cthi/id :child)
          child-mtx (gmt/matrix 4 0 0 1 -150 0)
          asks      (atom 0)
          pending-on-retry (atom false)
          ask! (mock/stub
                (fn [{:keys [cmd]}]
                  (if (= cmd :layout/propagate-modifiers)
                    (let [n (swap! asks inc)]
                      (when (= 1 n)
                        ;; Force the first commit to see a new objects map.
                        (ptk/emit! store (bump-page-objects page-id)))
                      (when (> n 1)
                        (swap! pending-on-retry #(or % (wrf/layout-worker-pending?))))
                      (rx/of {:transforms {child-id child-mtx}}))
                    (rx/empty))))]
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

(t/deftest layout-retry-binds-provenance-to-the-retried-objects
  (t/async
    done
    (let [store     (ths/setup-store (setup-file))
          page-id   (cthi/id :page-b)
          child-id  (cthi/id :child)
          board-id  (cthi/id :board)
          requests  (atom [])
          resolved  (atom [])
          ask       (mock/stub
                     (fn [message]
                       (if (= :layout/propagate-modifiers (:cmd message))
                         (do
                           (swap! requests conj (:objects message))
                           (when (= 1 (count @requests))
                             (ptk/emit! store (bump-page-objects page-id)))
                           (rx/of {:transforms {child-id (gmt/matrix 4 0 0 1 -150 0)}}))
                         (rx/empty))))
          event     (ptk/reify ::layout-with-provenance
                      ptk/WatchEvent
                      (watch [_ state _]
                        (dwm/layout-other-page
                         state page-id (dwm/create-modif-tree [board-id]
                                                              (ctm/reflow-modifiers))
                         {::dwm/resolve-reflow-group
                          (fn [engine-objects _objects _redo]
                            (swap! resolved conj engine-objects)
                            nil)
                          :revision-undo-group nil})))]
      (mock/with-mocks
        {mw/instance (js-obj)
         mw/ask! ask}
        (fn [inner-done]
          (ths/run-store
           store inner-done [event]
           (fn [_]
             (t/is (= 2 (count @requests)))
             (t/is (= 1 (count @resolved)))
             (t/is (identical? (second @requests) (first @resolved))))))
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

(t/deftest layout-worker-task-closes-when-preparing-the-result-throws
  (t/async
    done
    (let [errors (atom [])
          cause  (js/Error. "invalid layout result")
          store  (ths/setup-store (setup-file) {:on-error #(swap! errors conj %)})
          event  (worker-layout-event)
          ask    (mock/stub (fn [_]
                              (rx/of {:transforms {(cthi/id :child) child-mtx}})))]
      (mock/with-mocks
        {mw/instance (js-obj)
         mw/ask! ask
         dwm/commit-wasm-transforms (fn [& _] (throw cause))}
        (fn [inner-done]
          (ths/run-store
           store inner-done [event]
           (fn [new-state]
             (t/is (= [cause] @errors))
             (t/is (not (wrf/layout-worker-pending?)))
             (t/is (= 100 (child-width new-state))))))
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

(defn- component-file
  [file-id]
  (-> (cthf/sample-file nil :id file-id :page-label :page-a)
      (ctho/add-frame :main :x 0 :y 0 :width 500 :height 300)
      (cths/add-sample-shape :main-child :parent-label :main :width 100 :height 20)
      (cthc/make-component :component :main)
      (cthf/add-sample-page :page-b)
      (cthc/instantiate-component :component :copy {:children-labels [:child]})
      (ctho/add-frame :unrelated)
      (cths/add-sample-shape :unrelated-child :parent-label :unrelated :width 100 :height 20)
      (cthf/switch-to-page :page-a)))

(defn- ^:async check-propagated-layout-drain
  [{:keys [before-batch mixed retry buffer]}]
  (let [errors   (atom [])
        failure  (ex-info "Restore refused" {:type :validation})
        restore$ (rx/subject)
        respond  (fn [cmd {:keys [revn vern]}]
                   (case cmd
                     :restore-file-snapshot (rx/take 1 restore$)
                     :update-file-v2 (rx/observe-on :asap (rx/of (thp/save-response revn vern)))
                     (rx/empty)))]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [store file-id requests requests$]}]
         (let [file           (component-file file-id)
               page-id        (cthi/id :page-b)
               batch$         (rx/subject)
               asks$          (rx/subject)
               asks           (atom [])
               buffer-time    rx/buffer-time
               layout-events  (atom [])
               sub            (->> (ptk/input-stream store)
                                   (rx/filter (ptk/type? :layout/update))
                                   (rx/subs! #(swap! layout-events conj @%)))
               copy-child     (fn [objects]
                                (some #(when (= (cthi/id :main-child) (:shape-ref %)) %) (vals objects)))
               geometry       #(thp/shape-attr store file-id page-id (cthi/id %) :width)
               copy-width     #(-> (get-in @store [:files file-id :data :pages-index page-id :objects])
                                   (copy-child)
                                   :width)
               restore-called #(some (fn [[cmd]] (= cmd :restore-file-snapshot)) @requests)
               confirm        (fn []
                                (ptk/emit! store (versions/enter-restore (uuid/next)))
                                (ptk/emit! store (versions/confirm-restore
                                                  (:token (versions/get-version-controls @store)))))
               answer         (fn [index]
                                (let [{:keys [response boards objects]} (nth @asks index)
                                      transforms (cond-> {}
                                                   (contains? boards (cthi/id :copy))
                                                   (assoc (:id (copy-child objects)) (gmt/matrix 2 0 0 1 0 0))
                                                   (contains? boards (cthi/id :unrelated))
                                                   (assoc (cthi/id :unrelated-child) (gmt/matrix 2 0 0 1 0 0)))]
                                  (rx/push! response {:transforms transforms})))]
           (try
             (await
              (mock/with-mocks*
                {cf/flags            (disj cf/flags :file-catch-up)
                 st/state            store
                 refs/persistence    (l/derived :persistence store)
                 dwt/clear-thumbnail (mock/stub (constantly nil))
                 mw/instance         (js-obj)
                 mw/ask!             (mock/stub
                                      (fn [{:keys [cmd geometry-entries objects]}]
                                        (if (= cmd :layout/propagate-modifiers)
                                          (let [response (rx/subject)
                                                boards   (into #{} (map first) geometry-entries)]
                                            (swap! asks conj {:response response :boards boards :objects objects})
                                            (rx/push! asks$ true)
                                            (rx/take 1 response))
                                          (rx/empty))))
                 rx/buffer-time      (mock/stub (fn [ms events]
                                                  (if (= 100 ms)
                                                    (rx/buffer-until batch$ events)
                                                    (buffer-time ms events))))}
                (ptk/emit! store
                           (thp/open-file file-id (cthi/id :page-a) (:data file))
                           #(-> %
                                (assoc :workspace-load-id (uuid/next))
                                (update :features (fnil conj #{}) "render-wasm/v1"))
                           (dwsl/initialize-shape-layout)
                           (dwg/group-shapes (uuid/next) [(cthi/id :main-child)]))
                (t/is (some #(and (= page-id (:page-id %))
                                  (some #{(cthi/id :copy)} (:ids %))
                                  (::dch/derived-from %))
                            @layout-events)
                      "Grouping inside a main propagates to the other-page copy")
                (when mixed
                  (ptk/emit! store (ptk/data-event :layout/update
                                                   {:file-id file-id :page-id page-id
                                                    :ids [(cthi/id :unrelated)]})))
                (when buffer
                  (ptk/emit! store
                             (dwsh/update-shapes-buffer-start)
                             (dwsh/update-shapes [(cthi/id :unrelated-child)]
                                                 #(assoc % :name "Uncommitted draft")
                                                 {:page-id page-id})))
                (when before-batch (confirm))
                (rx/push! batch$ :flush)
                (await (async/wait-for #(<= (if mixed 2 1) (count @asks)) "the layout batches reach the worker"
                                       {:signal asks$}))
                (t/is (= (if mixed 2 1) (count @asks)))
                (when-not before-batch (confirm))
                (t/is (wrf/layout-worker-pending?))
                (await (async/settle))
                (t/is (not (restore-called)))

                (when retry
                  (ptk/emit! store (bump-page-objects page-id)))
                (let [index (first (keep-indexed (fn [index {:keys [boards]}]
                                                   (when (contains? boards (cthi/id :copy)) index))
                                                 @asks))]
                  (when mixed
                    (answer (if (= 0 index) 1 0)))
                  (answer index))

                (when buffer
                  (await (async/settle))
                  (t/is (wrf/layout-worker-pending?) "The same task still waits on the open buffer")
                  (t/is (= 100 (copy-width)))
                  (t/is (not (restore-called)))
                  (ptk/emit! store (dwsh/update-shapes-buffer-stop)))
                (when retry
                  (await (async/wait-for #(= (if mixed 3 2) (count @asks)) "the stale layout retries"
                                         {:signal asks$}))
                  (t/is (wrf/layout-worker-pending?) "The task survives the buffer and retry")
                  (answer (dec (count @asks))))
                (await (async/wait-for restore-called "restore starts after worker and save"
                                       {:signal requests$}))
                (t/is (= 200 (copy-width)))
                (t/is (= 100 (geometry :unrelated-child)))
                (t/is (not= "Uncommitted draft"
                            (thp/shape-name store file-id page-id (cthi/id :unrelated-child))))
                (t/is (not (wrf/layout-worker-pending?)))
                (let [saves (filter #(= :update-file-v2 (first %)) @requests)]
                  (t/is (some #(some #{:derived/reflow} (:tags %))
                              (mapcat (comp :commits second) saves))
                        "The restore RPC starts only after the geometry POST"))
                (rx/error! restore$ failure)
                (await (async/wait-for #(seq @errors) "restore failure reported"))
                (t/is (= 200 (copy-width)) "Failed restore keeps the saved reflow")))
             (finally
               (ptk/emit! store (dwsl/finalize-shape-layout))
               (rx/dispose! sub)))))
       respond #(swap! errors conj %)))))

(t/deftest ^:async restore-drains-admitted-other-page-layout-that-is-still-batched
  (await (check-propagated-layout-drain {:before-batch true})))

(t/deftest ^:async restore-drains-only-the-admitted-worker-through-retry-and-buffer-wait
  (await (check-propagated-layout-drain {:mixed true :retry true :buffer true})))
