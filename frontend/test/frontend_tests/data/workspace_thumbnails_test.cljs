;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-thumbnails-test
  (:require
   [app.common.thumbnails :as thc]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.persistence :as-alias dps]
   [app.main.data.workspace.thumbnails :as thumbnails]
   [app.main.rasterizer :as thr]
   [app.main.refs :as refs]
   [app.main.render :as render]
   [app.main.repo :as rp]
   [app.util.queue :as q]
   [app.util.timers :as tm]
   [app.util.webapi :as wapi]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

;; The qualified keyword used internally by app.main.data.workspace.thumbnails
;; for tracking the pending deletion queue in application state.
(def ^:private deletion-queue-key
  :app.main.data.workspace.thumbnails/thumbnails-deletion-queue)

(t/deftest extract-frame-changes-handles-cyclic-frame-links
  (let [page-id    (uuid/next)
        root-id    (uuid/next)
        shape-a-id (uuid/next)
        shape-b-id (uuid/next)
        event      {:changes [{:type :mod-obj
                               :page-id page-id
                               :id shape-a-id}]}
        old-data   {:pages-index
                    {page-id
                     {:objects
                      {root-id    {:id root-id :type :frame :frame-id uuid/zero}
                       shape-a-id {:id shape-a-id :type :rect :frame-id shape-b-id}
                       shape-b-id {:id shape-b-id :type :group :frame-id shape-a-id}}}}}
        new-data   {:pages-index
                    {page-id
                     {:objects
                      {root-id    {:id root-id :type :frame :frame-id uuid/zero}
                       shape-a-id {:id shape-a-id :type :rect :frame-id root-id}
                       shape-b-id {:id shape-b-id :type :group :frame-id shape-a-id
                                   :component-root true}}}}}]
    (t/is (= #{["frame" root-id]
               ["component" shape-b-id]}
             (#'thumbnails/extract-frame-changes page-id [event [old-data new-data]])))))

;; --- Batch deletion queue state management ---

(t/deftest clear-thumbnail-adds-to-deletion-queue
  (let [file-id   (uuid/next)
        object-id (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        uri       "blob:http://localhost/test-thumb"
        event     (thumbnails/clear-thumbnail file-id object-id)
        state     {:thumbnails {object-id {:uri uri :rendered-at nil}}}
        result    (ptk/update event state)]
    ;; Thumbnail removed from the map
    (t/is (nil? (get-in result [:thumbnails object-id])))
    ;; Object-id added to the deletion queue with its URI
    (t/is (= uri (get-in result [deletion-queue-key object-id])))))

(t/deftest clear-thumbnail-keeps-other-thumbnails
  (let [file-id    (uuid/next)
        object-id1 (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        object-id2 (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        uri1       "blob:http://localhost/thumb-1"
        uri2       "blob:http://localhost/thumb-2"
        event      (thumbnails/clear-thumbnail file-id object-id1)
        state      {:thumbnails {object-id1 {:uri uri1 :rendered-at nil}
                                 object-id2 {:uri uri2 :rendered-at nil}}}
        result     (ptk/update event state)]
    ;; Only the cleared thumbnail is removed
    (t/is (nil? (get-in result [:thumbnails object-id1])))
    (t/is (= uri2 (get-in result [:thumbnails object-id2 :uri])))
    ;; Only the cleared thumbnail is queued
    (t/is (= uri1 (get-in result [deletion-queue-key object-id1])))
    (t/is (nil? (get-in result [deletion-queue-key object-id2])))))

(t/deftest clear-thumbnail-accumulates-in-queue
  (let [file-id    (uuid/next)
        object-id1 (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        object-id2 (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        uri1       "blob:http://localhost/thumb-1"
        uri2       "blob:http://localhost/thumb-2"
        event1     (thumbnails/clear-thumbnail file-id object-id1)
        event2     (thumbnails/clear-thumbnail file-id object-id2)
        state      {:thumbnails {object-id1 {:uri uri1 :rendered-at nil}
                                 object-id2 {:uri uri2 :rendered-at nil}}}
        state1     (ptk/update event1 state)
        state2     (ptk/update event2 state1)]
    ;; Both removed from thumbnails
    (t/is (nil? (get-in state2 [:thumbnails object-id1])))
    (t/is (nil? (get-in state2 [:thumbnails object-id2])))
    ;; Both accumulated in the queue
    (t/is (= uri1 (get-in state2 [deletion-queue-key object-id1])))
    (t/is (= uri2 (get-in state2 [deletion-queue-key object-id2])))
    (t/is (= 2 (count (get state2 deletion-queue-key))))))

(t/deftest remove-from-deletion-queue-removes-entry
  (let [file-id   (uuid/next)
        object-id (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        event     (thumbnails/remove-from-deletion-queue object-id)
        state     {deletion-queue-key {object-id "blob:http://localhost/thumb"}}
        result    (ptk/update event state)]
    (t/is (nil? (get-in result [deletion-queue-key object-id])))
    (t/is (empty? (get result deletion-queue-key)))))

(t/deftest remove-from-deletion-queue-keeps-other-entries
  (let [file-id    (uuid/next)
        object-id1 (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        object-id2 (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        uri1       "blob:http://localhost/thumb-1"
        uri2       "blob:http://localhost/thumb-2"
        event      (thumbnails/remove-from-deletion-queue object-id1)
        state      {deletion-queue-key {object-id1 uri1
                                        object-id2 uri2}}
        result     (ptk/update event state)]
    ;; Only the specified entry is removed
    (t/is (nil? (get-in result [deletion-queue-key object-id1])))
    (t/is (= uri2 (get-in result [deletion-queue-key object-id2])))
    (t/is (= 1 (count (get result deletion-queue-key))))))

(t/deftest remove-before-clear-cancels-pending-delete
  (let [file-id   (uuid/next)
        object-id (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        uri       "blob:http://localhost/thumb"
        ;; Step 1: clear-thumbnail queues the delete
        state1    (ptk/update (thumbnails/clear-thumbnail file-id object-id)
                              {:thumbnails {object-id {:uri uri :rendered-at nil}}})
        ;; Step 2: remove-from-deletion-queue cancels the pending delete
        state2    (ptk/update (thumbnails/remove-from-deletion-queue object-id)
                              state1)]
    ;; Thumbnail was removed from :thumbnails map by clear-thumbnail
    (t/is (nil? (get-in state2 [:thumbnails object-id])))
    ;; But the deletion queue entry was cancelled by remove-from-deletion-queue
    (t/is (nil? (get-in state2 [deletion-queue-key object-id])))
    (t/is (empty? (get state2 deletion-queue-key)))))

(t/deftest clear-thumbnail-batch-drains-queue
  (let [file-id    (uuid/next)
        object-id1 (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        object-id2 (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
        uri1       "blob:http://localhost/thumb-1"
        uri2       "blob:http://localhost/thumb-2"
        ;; Build up the queue state manually (simulating accumulated clear-thumbnails)
        state      {deletion-queue-key {object-id1 uri1 object-id2 uri2}}
        event      (#'thumbnails/clear-thumbnail-batch)
        result     (ptk/update event state)]
    ;; The queue is drained from application state
    (t/is (empty? (get result deletion-queue-key)))))

(t/deftest clear-thumbnail-batch-empty-queue-noop
  (let [state  {deletion-queue-key {}}
        event  (#'thumbnails/clear-thumbnail-batch)
        result (ptk/update event state)]
    ;; Queue key removed from state; rest of state unchanged
    (t/is (empty? (get result deletion-queue-key)))
    (t/is (= (dissoc state deletion-queue-key) (dissoc result deletion-queue-key)))))

(t/deftest assoc-thumbnail-adds-to-map
  (let [object-id (thc/fmt-object-id (uuid/next) (uuid/next) (uuid/next) "frame")
        uri       "blob:http://localhost/new-thumb"
        event     (#'thumbnails/assoc-thumbnail object-id uri)
        state     {:thumbnails {}}
        result    (ptk/update event state)]
    (t/is (= uri (get-in result [:thumbnails object-id :uri])))
    (t/is (some? (get-in result [:thumbnails object-id :rendered-at])))))

(t/deftest duplicate-thumbnail-copies-entry
  (let [old-id  (thc/fmt-object-id (uuid/next) (uuid/next) (uuid/next) "frame")
        new-id  (thc/fmt-object-id (uuid/next) (uuid/next) (uuid/next) "frame")
        uri     "blob:http://localhost/dup-thumb"
        entry   {:uri uri :rendered-at nil}
        event   (thumbnails/duplicate-thumbnail old-id new-id)
        state   {:thumbnails {old-id entry}}
        result  (ptk/update event state)]
    (t/is (= entry (get-in result [:thumbnails old-id])))
    (t/is (= entry (get-in result [:thumbnails new-id])))))

;; --- Async WatchEvent tests ---

(defn- make-obj-ids
  "Helper to create n properly-formatted object-ids for a single file."
  [file-id n]
  (vec (repeatedly n #(thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame"))))

(t/deftest clear-thumbnail-batch-watch-calls-rpc-with-object-ids
  (t/async
    done
    (let [file-id (uuid/next)
          oids    (make-obj-ids file-id 3)
          state   {deletion-queue-key (zipmap oids (repeat "blob:http://test"))}
          event   (#'thumbnails/clear-thumbnail-batch)]
      (ptk/update event state)
      (mock/with-mocks
        {rp/cmd!             mock/rpc-cmd-mock
         tm/schedule-on-idle mock/schedule-on-idle-mock}
        (fn [done']
          (->> (ptk/watch event state nil)
               (rx/reduce conj [])
               (rx/subs!
                (fn [_] nil)
                (fn [err] (t/is (nil? err)) (done'))
                (fn [_]
                  (t/is (= 1 (count @mock/rpc-calls)))
                  (let [[{:keys [cmd params]}] @mock/rpc-calls]
                    (t/is (= :delete-file-object-thumbnails cmd))
                    (t/is (= (vec oids) (:object-ids params))))
                  (done')))))
        done))))

(t/deftest clear-thumbnail-batch-watch-partitions-large-batch
  (t/async
    done
    (let [file-id (uuid/next)
          oids    (make-obj-ids file-id 250)
          state   {deletion-queue-key (zipmap oids (repeat "blob:http://test"))}
          event   (#'thumbnails/clear-thumbnail-batch)]
      (ptk/update event state)
      (mock/with-mocks
        {rp/cmd!             mock/rpc-cmd-mock
         tm/schedule-on-idle mock/schedule-on-idle-mock}
        (fn [done']
          (->> (ptk/watch event state nil)
               (rx/reduce conj [])
               (rx/subs!
                (fn [_] nil)
                (fn [err] (t/is (nil? err)) (done'))
                (fn [_]
                  (t/is (= 2 (count @mock/rpc-calls)))
                  (let [[c1 c2] @mock/rpc-calls]
                    (t/is (= :delete-file-object-thumbnails (:cmd c1)))
                    (t/is (= :delete-file-object-thumbnails (:cmd c2)))
                    (t/is (= 200 (count (:object-ids (:params c1)))))
                    (t/is (= 50 (count (:object-ids (:params c2)))))
                    (t/is (= (set oids)
                             (set (concat (:object-ids (:params c1))
                                          (:object-ids (:params c2)))))))
                  (done')))))
        done))))

(t/deftest clear-thumbnail-batch-watch-revokes-blob-uris
  (t/async
    done
    (let [file-id (uuid/next)
          oids    (make-obj-ids file-id 2)
          uris    ["blob:http://localhost/thumb-1"
                   "blob:http://localhost/thumb-2"]
          state   {deletion-queue-key (zipmap oids uris)}
          event   (#'thumbnails/clear-thumbnail-batch)]
      (ptk/update event state)
      (mock/with-mocks
        {rp/cmd!             mock/rpc-cmd-mock
         wapi/revoke-uri     mock/revoke-uri-mock
         tm/schedule-on-idle mock/schedule-on-idle-mock}
        (fn [done']
          (->> (ptk/watch event state nil)
               (rx/reduce conj [])
               (rx/subs!
                (fn [_] nil)
                (fn [err] (t/is (nil? err)) (done'))
                (fn [_]
                  (t/is (= (set uris) (set @mock/revoked-uris)))
                  (done')))))
        done))))

(t/deftest clear-thumbnail-batch-watch-empty-queue-no-rpc
  (t/async
    done
    (let [event (#'thumbnails/clear-thumbnail-batch)
          state {}]
      (ptk/update event state)
      (mock/with-mocks
        {rp/cmd!             mock/rpc-cmd-mock
         tm/schedule-on-idle mock/schedule-on-idle-mock}
        (fn [done']
          (->> (ptk/watch event state nil)
               (rx/reduce conj [])
               (rx/subs!
                (fn [_] nil)
                (fn [err] (t/is (nil? err)) (done'))
                (fn [_]
                  (t/is (empty? @mock/rpc-calls))
                  (done')))))
        done))))

(t/deftest clear-thumbnail-watch-emits-batch-after-debounce
  (t/async
    done
    (let [file-id   (uuid/next)
          object-id (thc/fmt-object-id file-id (uuid/next) (uuid/next) "frame")
          uri       "blob:http://localhost/thumb"
          state     {:thumbnails {object-id {:uri uri :rendered-at nil}}}
          event     (thumbnails/clear-thumbnail file-id object-id)]
      (ptk/update event state)
      (mock/with-mocks
        {rx/timer mock/timer-mock}
        (fn [done']
          (let [stream (rx/subject)]
            (->> (ptk/watch event state stream)
                 (rx/reduce conj [])
                 (rx/subs!
                  (fn [events]
                    (t/is (= 1 (count events)))
                    (t/is (ptk/event? (first events)))
                    (done'))
                  (fn [err] (t/is (nil? err)) (done'))
                  nil))))
        done))))

(t/deftest update-thumbnails-sends-one-batch-rpc
  (t/async
    done
    (let [file-id (uuid/next)
          page-id (uuid/next)
          items   [["frame" (uuid/next)] ["frame" (uuid/next)]]
          blobs   [(js/Blob. #js ["a"]) (js/Blob. #js ["b"])]
          index   (volatile! -1)
          event   (thumbnails/update-thumbnails file-id page-id items "test")]
      (mock/with-mocks
        {q/enqueue-unique        (fn [_ _ _] (rx/of (nth blobs (vswap! index inc))))
         wapi/create-uri         (fn [_] "blob:http://localhost/thumb")
         rp/cmd!                 mock/rpc-cmd-mock
         tm/schedule-on-idle     mock/schedule-on-idle-mock}
        (fn [done']
          (->> (ptk/watch event {} (rx/subject))
               (rx/reduce conj [])
               (rx/subs!
                (fn [events]
                  (t/is (= 4 (count events)))
                  (t/is (= 1 (count @mock/rpc-calls)))
                  (let [{:keys [cmd params]} (first @mock/rpc-calls)]
                    (t/is (= :create-file-object-thumbnails cmd))
                    (t/is (= file-id (:file-id params)))
                    (t/is (= 2 (count (:object-ids params))))
                    (t/is (= ["frame" "frame"] (vec (:tags params))))
                    (t/is (= 2 (count (:media params)))))
                  (done'))
                (fn [err] (t/is (nil? err)) (done'))
                nil)))
        done))))

(t/deftest update-thumbnails-sends-no-rpc-without-blobs
  (t/async
    done
    (let [file-id (uuid/next)
          page-id (uuid/next)
          items   [["frame" (uuid/next)]]
          event   (thumbnails/update-thumbnails file-id page-id items "test")]
      (mock/with-mocks
        {q/enqueue-unique    (fn [_ _ _] (rx/empty))
         rp/cmd!            mock/rpc-cmd-mock
         tm/schedule-on-idle mock/schedule-on-idle-mock}
        (fn [done']
          (->> (ptk/watch event {} (rx/subject))
               (rx/reduce conj [])
               (rx/subs!
                (fn [_] (t/is (empty? @mock/rpc-calls)) (done'))
                (fn [err] (t/is (nil? err)) (done'))
                nil)))
        done))))

(t/deftest update-thumbnails-excludes-cleared-object
  (t/async
    done
    (let [file-id (uuid/next)
          page-id (uuid/next)
          shape1  (uuid/next)
          shape2  (uuid/next)
          oid1    (thc/fmt-object-id file-id page-id shape1 "frame")
          oid2    (thc/fmt-object-id file-id page-id shape2 "frame")
          blob1   (js/Blob. #js ["a"])
          blob2   (js/Blob. #js ["b"])
          uris    (atom [])
          renders [(rx/subject) (rx/subject)]
          index   (volatile! -1)
          stream  (rx/subject)
          event   (thumbnails/update-thumbnails file-id page-id
                                                [["frame" shape1] ["frame" shape2]]
                                                "test")]
      (mock/with-mocks
        {q/enqueue-unique    (fn [_ _ _] (nth renders (vswap! index inc)))
         wapi/create-uri     (fn [blob]
                               (swap! uris conj blob)
                               "blob:http://localhost/thumb")
         rp/cmd!             mock/rpc-cmd-mock
         tm/schedule-on-idle mock/schedule-on-idle-mock}
        (fn [done']
          (let [observed (ptk/watch event {} stream)]
            (rx/push! stream (thumbnails/clear-thumbnail file-id oid1))
            (->> observed
                 (rx/reduce conj [])
                 (rx/subs!
                  (fn [_]
                    (t/is (= 1 (count @mock/rpc-calls)))
                    (let [{:keys [cmd params]} (first @mock/rpc-calls)]
                      (t/is (= :create-file-object-thumbnails cmd))
                      (t/is (= [oid2] (vec (:object-ids params))))
                      (t/is (= 1 (count (:media params)))))
                    (t/is (= [blob2] @uris))
                    (done'))
                  (fn [err] (t/is (nil? err)) (done'))
                  nil)))
          (rx/push! (nth renders 0) blob1)
          (rx/push! (nth renders 1) blob2)
          (rx/end! (nth renders 0))
          (rx/end! (nth renders 1)))
        done))))

(t/deftest ^:async update-thumbnails-continues-after-render-error
  ;; Scenario: the first render of a batch fails while the second succeeds.
  ;; Proves: the failure does not stop the queue, the batch still sends the
  ;; valid item, and no error escapes to the event stream.
  (let [file-id    (uuid/next)
        page-id    (uuid/next)
        shape-1    (uuid/next)
        shape-2    (uuid/next)
        valid-blob (js/Blob. #js ["ok"])
        enqueue    q/enqueue-unique
        queue      (q/create (fn [_ _] false) 10000)
        renders    (atom 0)
        event      (thumbnails/update-thumbnails
                    file-id page-id
                    [["frame" shape-1] ["frame" shape-2]]
                    "test")]
    (await
     (mock/with-mocks*
       {q/enqueue-unique   (fn [_ request f]
                             (enqueue queue request f))
        render/render-frame (fn
                              ([_ _ _] (rx/of ::frame))
                              ([_ _ _ _] (rx/of ::frame)))
        thr/render          (fn [_]
                              (if (= 1 (swap! renders inc))
                                (rx/throw (ex-info "render failed" {}))
                                (rx/of valid-blob)))
        wapi/create-uri     (fn [_] "blob:http://localhost/thumb")
        rp/cmd!             mock/rpc-cmd-mock
        tm/schedule-on-idle mock/schedule-on-idle-mock}
       (let [observed (ptk/watch event {} (rx/subject))]
         (await (async/observe observed :timeout-ms 5000))
         (t/is (= 2 @renders))
         (t/is (= 1 (count @mock/rpc-calls)))
         (let [{:keys [cmd params]} (first @mock/rpc-calls)]
           (t/is (= :create-file-object-thumbnails cmd))
           (t/is (= 1 (count (:media params))))
           (t/is (= 1 (count (:object-ids params)))))
         (q/clear! queue))))))

(t/deftest ^:async update-thumbnails-continues-after-synchronous-render-throw
  ;; Scenario: producing the render stream throws synchronously for the
  ;; first item, while the second succeeds. Proves: `rx/defer` turns the
  ;; throw into an item completion, so the queue advances and the batch
  ;; still sends the valid item.
  (let [file-id    (uuid/next)
        page-id    (uuid/next)
        shape-1    (uuid/next)
        shape-2    (uuid/next)
        valid-blob (js/Blob. #js ["ok"])
        enqueue    q/enqueue-unique
        queue      (q/create (fn [_ _] false) 10000)
        renders    (atom 0)
        event      (thumbnails/update-thumbnails
                    file-id page-id
                    [["frame" shape-1] ["frame" shape-2]]
                    "test")]
    (await
     (mock/with-mocks*
       {q/enqueue-unique    (fn [_ request f]
                              (enqueue queue request f))
        render/render-frame (fn
                              ([_ _ _]
                               (if (= 1 (swap! renders inc))
                                 (throw (ex-info "synchronous render failed" {}))
                                 (rx/of ::frame)))
                              ([_ _ _ _] (rx/of ::frame)))
        thr/render          (fn [_] (rx/of valid-blob))
        wapi/create-uri     (fn [_] "blob:http://localhost/thumb")
        rp/cmd!             mock/rpc-cmd-mock
        tm/schedule-on-idle mock/schedule-on-idle-mock}
       (let [observed (ptk/watch event {} (rx/subject))]
         (await (async/observe observed :timeout-ms 5000))
         (t/is (= 2 @renders))
         (t/is (= 1 (count @mock/rpc-calls)))
         (let [{:keys [cmd params]} (first @mock/rpc-calls)]
           (t/is (= :create-file-object-thumbnails cmd))
           (t/is (= 1 (count (:media params))))
           (t/is (= 1 (count (:object-ids params)))))
         (q/clear! queue))))))

(defn- frame-data
  "Builds file data with one root frame per id, so `extract-frame-changes`
  resolves each change to its own frame."
  [file-id page-id frame-ids]
  {:id file-id
   :pages [page-id]
   :pages-index
   {page-id {:id page-id
             :objects (into {}
                            (map (fn [id]
                                   [id {:id id :name "frame" :type :frame
                                        :frame-id uuid/zero}]))
                            frame-ids)}}})

(defn- commit-event
  [file-id page-id frame-id]
  (ptk/reify ::dch/commit
    cljs.core/IDeref
    (-deref [_]
      {:file-id file-id
       :changes [{:type :mod-obj :page-id page-id :id frame-id}]})))

(defn- collect-batches
  "Subscribes to the watcher and records the size of every
  `update-thumbnails` event it emits. Subscription errors land in
  `errors`, so a silent watcher failure cannot pass for an idle one."
  [event state stream sizes errors]
  (rx/subs! (fn [ev]
              (when (and (ptk/event? ev)
                         (= ::thumbnails/update-thumbnails (ptk/type ev)))
                (swap! sizes conj (count (deref ev)))))
            (fn [cause]
              (swap! errors conj cause))
            (fn [])
            (ptk/watch event state stream)))

(defn- push-commits
  [stream file-id page-id frame-ids]
  (run! #(rx/push! stream (commit-event file-id page-id %)) frame-ids)
  ;; The commits branch delivers asynchronously while the notifier does
  ;; not, so let the buffer receive every change before flushing it.
  (async/settle))

(defn- watcher-setup
  [frame-ids]
  (let [file-id (uuid/next)
        page-id (uuid/next)
        data    (frame-data file-id page-id frame-ids)]
    {:file-id file-id
     :page-id page-id
     :data    data
     :state   {:files {file-id {:data data}}}}))

(t/deftest ^:async watch-state-changes-partitions-batches-of-25
  ;; Scenario: 30 distinct frame changes arrive in one burst. Proves: the
  ;; watcher emits two batches of 25 and 5, never exceeding the RPC cap.
  (let [frame-ids (vec (repeatedly 30 uuid/next))
        {:keys [file-id page-id data state]} (watcher-setup frame-ids)
        stream    (rx/subject)
        sizes     (atom [])
        errors    (atom [])]
    (await
     (mock/with-mocks*
       {refs/workspace-data (atom data)
        rx/debounce         (fn [_ ob] ob)}
       (let [sub (collect-batches
                  (thumbnails/watch-state-changes file-id page-id)
                  state stream sizes errors)]
         (await (push-commits stream file-id page-id frame-ids))
         (rx/push! stream (ptk/event ::dps/commit-persisted))
         (await (async/wait-for #(= 2 (count @sizes)) "two batches"))
         (t/is (= [25 5] @sizes))
         (t/is (empty? @errors))
         (rx/dispose! sub))))))

(t/deftest ^:async watch-state-changes-deduplicates-repeated-frames
  ;; Scenario: 31 changes repeat one frame. Proves: the watcher deduplicates
  ;; before partitioning, so it still emits 25 and 5.
  (let [frame-ids (vec (repeatedly 30 uuid/next))
        repeated  (conj frame-ids (first frame-ids))
        {:keys [file-id page-id data state]} (watcher-setup frame-ids)
        stream    (rx/subject)
        sizes     (atom [])
        errors    (atom [])]
    (await
     (mock/with-mocks*
       {refs/workspace-data (atom data)
        rx/debounce         (fn [_ ob] ob)}
       (let [sub (collect-batches
                  (thumbnails/watch-state-changes file-id page-id)
                  state stream sizes errors)]
         (await (push-commits stream file-id page-id repeated))
         (rx/push! stream (ptk/event ::dps/commit-persisted))
         (await (async/wait-for #(= 2 (count @sizes)) "two batches"))
         (t/is (= [25 5] @sizes))
         (t/is (empty? @errors))
         (rx/dispose! sub))))))

(t/deftest ^:async watch-state-changes-emits-no-batch-without-changes
  ;; Scenario: the notifier fires with an empty buffer. Proves: the watcher
  ;; stays subscribed and emits no batch.
  (let [frame-ids (vec (repeatedly 2 uuid/next))
        {:keys [file-id page-id data state]} (watcher-setup frame-ids)
        stream    (rx/subject)
        sizes     (atom [])
        errors    (atom [])]
    (await
     (mock/with-mocks*
       {refs/workspace-data (atom data)
        rx/debounce         (fn [_ ob] ob)}
       (let [sub (collect-batches
                  (thumbnails/watch-state-changes file-id page-id)
                  state stream sizes errors)]
         (rx/push! stream (ptk/event ::dps/commit-persisted))
         (await (async/settle))
         (t/is (empty? @sizes))
         (t/is (empty? @errors))
         (rx/dispose! sub))))))
