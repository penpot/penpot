;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-sync-test
  "Tests for saving library syncs and marking libraries as synced."
  (:require
   [app.common.geom.matrix :as gmt]
   [app.common.geom.point :as gpt]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.time :as ct]
   [app.common.types.file :as ctf]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.thumbnails :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.tokens.helpers.state :as tohs]
   [okulary.core :as l]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(def ^:private synced-at
  (ct/inst 1000))

(defn- library-store
  "A store with the open file `file-id` and its libraries, last synced at
   `synced-at`."
  [file-id & library-ids]
  (ptk/store {:state {:current-file-id file-id
                      :permissions {:can-edit true}
                      :files (into {file-id {:id file-id
                                             :data (ctf/make-file-data file-id)}}
                                   (map (fn [library-id]
                                          [library-id {:id library-id
                                                       :library-of file-id
                                                       :synced-at synced-at
                                                       :modified-at synced-at
                                                       :data (ctf/make-file-data library-id)}]))
                                   library-ids)}
              :on-error #(t/is false (str %))}))

(defn- ^:async sync-library
  "Syncs the library and lets the save end with `saved`, an observable for
  `dps/wait-persisted`; `before-save` runs once the sync started. Waits until
  `settled?`, given the commands sent and the library sync date, is true,
  then calls `check` with them, the store and the file ids, and awaits
  what it returns."
  [saved before-save settled? check]
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        store      (library-store file-id library-id)
        commands   (atom [])
        result     #(hash-map :commands @commands
                              :synced-at (get-in @store [:files library-id :synced-at])
                              :store store
                              :file-id file-id
                              :library-id library-id)]
    (await
     (mock/with-mocks*
       {rx/timer          (mock/stub (fn [& _] (rx/of 0)))
        dps/wait-persisted (mock/stub (fn [& _] saved))
        rp/cmd!           (mock/stub (fn [cmd _]
                                       (swap! commands conj cmd)
                                       (rx/of nil)))}
       (ptk/emit! store (dwl/sync-file file-id library-id))
       (await (async/wait-for #(not= synced-at (:synced-at (result)))
                              "the sync moves the sync date forward"))
       (before-save store file-id)
       (await (async/wait-for #(settled? (result)) "the sync settles"))
       (await (async/settle))
       (await (check (result)))))))

;; Scenario: the sync's commits are saved. Proves: the library is marked as
;; synced on the server.
(t/deftest ^:async a-saved-sync-marks-the-library-as-synced
  (await
   (sync-library (rx/of :saved)
                 (fn [_ _])
                 #(seq (:commands %))
                 (fn [{:keys [commands]}]
                   (t/is (= [:update-file-library-sync-status] commands))))))

;; The rejection can arrive while the sync emits its changes. Even when
;; the queue settles, the live model may still be in the preview backup.
(t/deftest ^:async a-fast-rejection-restores-the-sync-date-but-waits-for-live-rollback
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        undo-group (uuid/next)
        other-file (uuid/next)
        store      (library-store file-id library-id)
        calls      (atom [])
        targets    {:file-ids #{file-id} :undo-groups #{undo-group}}]
    (await
     (mock/with-mocks*
       {rx/timer             (mock/stub (fn [& _] (rx/of 0)))
        dps/wait-persisted   (mock/stub (fn [& _] (rx/observe-on :async (rx/of :saved))))
        dwl/notify-sync-file (mock/stub (fn [] #(update % ::notices (fnil inc 0))))
        rp/cmd!              (mock/stub (fn [cmd _]
                                          (swap! calls conj cmd)
                                          (rx/of nil)))}
       (->> (ptk/input-stream store)
            (rx/filter (ptk/type? ::dwl/set-updating-library))
            (rx/take 1)
            (rx/subs! (fn [_]
                        (ptk/emit! store
                                   #(assoc-in % [:workspace-global :preview-id] (uuid/next))
                                   (ptk/data-event ::dps/save-rejected targets)))))
       (ptk/emit! store (dwl/sync-file file-id library-id nil nil undo-group))
       (await (async/settle))

       (t/is (= synced-at (get-in @store [:files library-id :synced-at])))
       (t/is (empty? @calls) "a settled queue does not make the rejected sync successful")
       (t/is (nil? (::notices @store)) "the rejection alone does not check the notice")

       (ptk/emit! store
                  (ptk/data-event ::dps/rolled-back (assoc targets :undo-groups #{(uuid/next)}))
                  (ptk/data-event ::dps/rolled-back (assoc targets :file-ids #{other-file})))
       (await (async/settle))
       (t/is (nil? (::notices @store)) "unrelated rollbacks do not check the notice")

       (ptk/emit! store
                  #(update % :workspace-global dissoc :preview-id)
                  (ptk/data-event ::dps/rolled-back targets))
       (await (async/wait-for-store store #(= 1 (::notices @store)) "the live rollback checks the notice"))
       (ptk/emit! store (ptk/data-event ::dps/rolled-back targets))
       (await (async/settle))
       (t/is (= 1 (::notices @store)) "the notice is checked once")))))

(t/deftest ^:async rejection-of-a-multi-file-group-does-not-cancel-another-library-sync
  (let [file-id    (uuid/next)
        other-file (uuid/next)
        library-a  (uuid/next)
        library-b  (uuid/next)
        group-a    (uuid/next)
        store      (library-store file-id library-a library-b)
        saved      (rx/subject)
        calls      (atom [])]
    (await
     (mock/with-mocks*
       {rx/timer           (mock/stub (fn [& _] (rx/of 0)))
        dps/wait-persisted (mock/stub (fn [& _] (rx/observe-on :async saved)))
        rp/cmd!            (mock/stub (fn [cmd params]
                                        (swap! calls conj [cmd params])
                                        (rx/of nil)))}
       (ptk/emit! store (dwl/sync-file file-id library-a nil nil group-a)
                  (dwl/sync-file file-id library-b))
       (let [date-a (get-in @store [:files library-a :synced-at])
             date-b (get-in @store [:files library-b :synced-at])]
         (ptk/emit! store (ptk/data-event ::dps/save-rejected
                                          {:file-ids #{other-file} :undo-groups #{group-a}}))
         (await (async/settle))
         (t/is (not= synced-at date-a))
         (t/is (= date-a (get-in @store [:files library-a :synced-at]))
               "a matching group in another file does not cancel the sync")

         (ptk/emit! store (ptk/data-event ::dps/save-rejected
                                          {:file-ids #{other-file file-id} :undo-groups #{group-a}}))
         (rx/push! saved :saved)
         (rx/end! saved)
         (await (async/settle))
         (t/is (= synced-at (get-in @store [:files library-a :synced-at])))
         (t/is (not= synced-at date-b))
         (t/is (= date-b (get-in @store [:files library-b :synced-at])))
         (t/is (= [[:update-file-library-sync-status {:file-id file-id :library-id library-b}]]
                  @calls)))
       (rx/dispose! store)))))

(t/deftest ^:async a-new-workspace-opening-does-not-inherit-a-rejected-sync-notice
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        undo-group (uuid/next)
        store      (library-store file-id library-id)
        targets    {:file-ids #{file-id} :undo-groups #{undo-group}}]
    (await
     (mock/with-mocks*
       {rx/timer             (mock/stub (fn [& _] (rx/of 0)))
        dps/wait-persisted   (mock/stub (fn [& _] (rx/observe-on :async (rx/of :saved))))
        dwl/notify-sync-file (mock/stub (fn [] #(update % ::notices (fnil inc 0))))
        rp/cmd!              (mock/stub (fn [_ _] (rx/of nil)))}
       (ptk/emit! store (dwl/sync-file file-id library-id nil nil undo-group)
                  (ptk/data-event ::dps/save-rejected targets))
       (await (async/settle))
       (t/is (= synced-at (get-in @store [:files library-id :synced-at])))

       (ptk/emit! store (ptk/data-event ::dw/initialize-workspace nil)
                  (ptk/data-event ::dps/rolled-back targets))
       (await (async/settle))
       (t/is (nil? (::notices @store)))))))

;; Scenario: the save of the sync's commits fails for good, so waiting for
;; it ends with no value; later an edit of the same file is rejected.
;; Proves: the library is not marked as synced, its sync date goes back,
;; and the later rollback leaves the date alone.
(t/deftest ^:async a-failed-sync-save-ends-the-sync
  (let [saved (rx/subject)]
    (await
     (sync-library saved
                   ;; The save fails for good: the wait ends with no value
                   (fn [_ _] (rx/end! saved))
                   #(= synced-at (:synced-at %))
                   (^:async fn [{:keys [commands store file-id library-id]}]
                     (t/is (empty? commands))
                     (let [later (ct/inst 5000)]
                       (ptk/emit! store
                                  #(assoc-in % [:files library-id :synced-at] later)
                                  (ptk/data-event ::dps/rolled-back {:file-ids #{file-id}}))
                       (await (async/settle))
                       (t/is (= later (get-in @store [:files library-id :synced-at]))
                             "a later rollback does not wake the ended sync")))))))

;; Scenario: the user becomes a viewer right after "Update", so the save of
;; the sync's commits fails for good; when edit rights come back, the
;; release of the failed save undoes the sync. Proves: the update notice is
;; checked again, as after a rejected sync, instead of waiting for a reload.
(t/deftest ^:async a-released-sync-checks-the-update-notice-again
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        store      (library-store file-id library-id)
        waits      (atom 0)
        notified   (atom 0)]
    (await
     (mock/with-mocks*
       {rx/timer             (mock/stub (fn [& _] (rx/of 0)))
        ;; The first wait ends with the failed save, the next ones saved
        dps/wait-persisted   (mock/stub (fn [& _]
                                          (if (= 1 (swap! waits inc))
                                            (rx/empty)
                                            (rx/of :saved))))
        dwl/notify-sync-file (mock/stub (fn []
                                          (swap! notified inc)
                                          (ptk/data-event ::notified {})))
        rp/cmd!              (mock/stub (fn [_ _] (rx/of nil)))}
       (ptk/emit! store (dwl/sync-file file-id library-id))
       (await (async/wait-for #(= 1 @waits) "the save of the sync fails"))
       (await (async/settle))
       (t/is (= synced-at (get-in @store [:files library-id :synced-at])))
       (t/is (zero? @notified) "a failed save alone shows no notice")

       ;; The role change that brings edit rights back releases the save
       (ptk/emit! store (ptk/data-event ::dps/rolled-back {:file-ids #{file-id}}))
       (await (async/wait-for #(= 1 @notified) "the release checks the update notice"))))))

(defn- get-sent-commits
  [requests]
  (into []
        (comp (filter #(= :update-file-v2 (first %)))
              (mapcat (fn [[_ {:keys [id commits]}]]
                        (map #(assoc % :file-id id) commits))))
        @requests))

(defn- ^:async flush-commits
  [{:keys [store requests]} n]
  (let [before (count (get-sent-commits requests))]
    (ptk/emit! store ::dps/force-persist)
    (await (async/wait-for #(>= (count (get-sent-commits requests)) (+ before n))
                           "the commits are sent to update-file-v2"))
    (await (async/wait-for-store store #(empty? (get-in % [:persistence :queue]))
                                 "the save settles"))
    (subvec (get-sent-commits requests) before)))

(defn- with-library-persistence
  "Runs `scenario` with a mocked save RPC. `respond` returns the save response stream."
  ([scenario]
   (with-library-persistence scenario (fn [{:keys [revn vern]}] (rx/of (thp/save-response revn vern)))))
  ([scenario respond]
   (thp/with-persistence
     (^:async fn [{:keys [store] :as fixture}]
       (let [commits (atom [])
             sub     (->> (ptk/input-stream store)
                          (rx/filter dch/commit?)
                          (rx/map deref)
                          (rx/subs! #(swap! commits conj %)))]
         (try
           (await
            (mock/with-mocks*
              {cf/flags             (conj cf/flags :component-thumbnails)
               refs/workspace-data  (l/derived dsh/lookup-file-data store)
               refs/persistence     (l/derived :persistence store)
               st/state             store
               dwt/clear-thumbnail  (mock/stub (constantly nil))
               dwt/update-thumbnail (mock/stub (constantly nil))}
              (ptk/emit! store (tohs/watch-undo-stack))
              (await (scenario (assoc fixture :commits commits)))))
           (finally (rx/dispose! sub)))))
     (fn [cmd params]
       (if (= cmd :update-file-v2)
         (rx/observe-on :asap (respond params))
         (rx/of nil))))))

(defn- with-external-library
  [scenario]
  (with-library-persistence
    (^:async fn [{:keys [store file-id] :as fixture}]
      (let [library  (-> (cthf/sample-file :library)
                         (ctho/add-simple-component :component :main :main-child
                                                    :child-params {:opacity 1}))
            lib-id   (:id library)
            lib-page (cthf/current-page-id library)
            color-id (uuid/next)
            library  (assoc-in library [:data :colors color-id] {:id color-id :color "#ff0000" :opacity 1})
            file     (-> (cthf/sample-file nil :id file-id)
                         (cthc/instantiate-component :component :copy
                                                     {:library library :children-labels [:copy-child]})
                         (cthc/instantiate-component :component :sibling
                                                     {:library library :children-labels [:sibling-child]})
                         (ctho/add-frame-with-child :frame :colored
                                                    :child-params {:fills [{:fill-color "#000000" :fill-opacity 1
                                                                            :fill-color-ref-id color-id
                                                                            :fill-color-ref-file lib-id}]}))
            page-id  (cthf/current-page-id file)]
        (ptk/emit! store (thp/open-file-with-library file-id lib-id page-id (:data file) (:data library))
                   #(update-in % [:files lib-id] assoc :library-of file-id :synced-at synced-at))
        (await (scenario (assoc fixture :page-id page-id :lib-id lib-id :lib-page lib-page)))))))

(defn- change-opacity
  [page-id shape-label from to params]
  (let [shape-id (cthi/id shape-label)]
    (dch/commit-changes
     (assoc params
            :redo-changes [(thp/set-attr page-id shape-id :opacity to)]
            :undo-changes [(thp/set-attr page-id shape-id :opacity from)]))))

(t/deftest ^:async directed-component-sync-saves-only-the-changed-component
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id page-id lib-id lib-page] :as fixture}]
       (let [group (uuid/next)]
         (ptk/emit! store (change-opacity lib-page :main-child 1 0.5 {:file-id lib-id :undo-group group})
                    (dwl/sync-file file-id lib-id :components (cthi/id :component) group))
         (let [sent (await (flush-commits fixture 2))]
           (t/is (= #{[lib-id group []] [file-id group [:derived/component-sync]]}
                    (into #{} (map (juxt :file-id :undo-group :tags)) sent)))
           (t/is (= 0.5 (thp/shape-attr store file-id page-id (cthi/id :copy-child) :opacity)))
           (t/is (= "#000000" (-> (thp/shape-attr store file-id page-id (cthi/id :colored) :fills)
                                  first :fill-color)))))))))

(t/deftest ^:async directed-component-sync-with-no-redo-does-not-save
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id lib-id requests]}]
       (ptk/emit! store (dwl/sync-file file-id lib-id :components (cthi/id :component))
                  ::dps/force-persist)
       (await (async/settle))
       (t/is (empty? (get-sent-commits requests)))))))

(defn- check-auto-grow-sync-commits
  [store commits sent local-group revision-group]
  (let [tags       [:derived/component-sync :derived/text-resize :derived/reflow]
        undo-items (get-in @store [:workspace-undo :items])]
    (t/is (= (mapv hash-set tags) (mapv :revision-tags commits)))
    (t/is (= (repeat 3 {:revision-undo-group revision-group})
             (map #(select-keys % [:revision-undo-group]) commits)))
    (t/is (= (repeat 3 local-group) (map :undo-group commits)))
    (t/is (true? (:skip-component-sync? (second commits))))
    (t/is (= (mapv vector tags) (mapv :tags sent)))
    (t/is (= (repeat 3 {:undo-group revision-group})
             (map #(select-keys % [:undo-group]) sent)))
    (t/is (= (mapv (juxt :id :redo-changes) commits)
             (mapv (juxt :commit-id :changes) sent)))
    (t/is (= #{local-group} (into #{} (map :undo-group) undo-items)))
    (t/is (= (mapcat :redo-changes commits) (mapcat :redo-changes undo-items)))))

(defn- ^:async check-auto-grow-sync
  [revision-group]
  (let [ack$ (rx/subject)]
    (thw/setup-wasm-mocks!)
    (try
      (await
       (with-library-persistence
         (^:async fn [{:keys [store file-id requests requests$ commits]}]
           (let [old-content (txt/change-text nil "Short")
                 new-content (txt/change-text old-content "New library text")
                 library     (-> (cthf/sample-file :text-library)
                                 (ctho/add-frame :main-board
                                                 (assoc dwsl/initial-flex-layout
                                                        :layout-padding {:p1 0 :p2 12 :p3 0 :p4 12}))
                                 (cths/add-sample-shape :main-text :type :text :parent-label :main-board
                                                        :grow-type :auto-width :width 50 :height 20
                                                        :content old-content)
                                 (cthc/make-component :text-component :main-board))
                 file        (-> (cthf/sample-file nil :id file-id)
                                 (cthc/instantiate-component :text-component :copy-board
                                                             {:library library :children-labels [:copy-text]}))
                 library     (cths/update-shape library :main-text :content new-content)
                 lib-id      (:id library)
                 page-id     (cthf/current-page-id file)
                 copy-id     (cthi/id :copy-text)
                 board-id    (cthi/id :copy-board)
                 original-x  (:x (cths/get-shape file :copy-text))
                 local-group (uuid/next)
                 layout$     (rx/subject)
                 confirm$    (rx/subject)
                 propagate   wasm.api/propagate-modifiers
                 buffer-time rx/buffer-time
                 timer       rx/timer
                 get-attr    (partial thp/shape-attr store file-id page-id copy-id)
                 confirm-rpc [:update-file-library-sync-status {:file-id file-id :library-id lib-id}]]
             (await
              (mock/with-mocks*
                {wasm.api/propagate-modifiers
                 (fn [entries snap-pixel? snap-ignore-axis]
                   ;; The resize uses the requested transform; layout moves the text in its board.
                   (if (some #(= board-id (first %)) entries)
                     [[copy-id (gmt/translate-matrix (gpt/point 12 0))]]
                     (propagate entries snap-pixel? snap-ignore-axis)))
                 rx/buffer-time
                 (mock/stub (fn [ms events]
                              (if (= 100 ms)
                                (rx/buffer-until layout$ events)
                                (buffer-time ms events))))
                 rx/timer
                 (mock/stub (fn [& args]
                              (if (= [3000] args)
                                (rx/take 1 confirm$)
                                (apply timer args))))}
                (try
                  (ptk/emit! store
                             (thp/open-file-with-library file-id lib-id page-id (:data file) (:data library))
                             #(-> %
                                  (update :features (fnil conj #{}) "render-wasm/v1")
                                  (update-in [:files lib-id] assoc :library-of file-id :synced-at synced-at))
                             (dwsl/initialize-shape-layout)
                             (dwl/sync-file file-id lib-id nil nil local-group {:revision-undo-group revision-group}))
                  ;; The WASM fixture measures text at 100x20. Release layout after resize.
                  (await (async/wait-for-store store #(= 100 (get-attr :width))
                                               "the synced text resizes"))
                  (t/is (= new-content (get-attr :content)))
                  (rx/push! layout$ :reflow)
                  (await (async/wait-for-store store #(= (+ original-x 12) (get-attr :x))
                                               "layout moves the synced text"))
                  (ptk/emit! store ::dps/force-persist)
                  (await (async/wait-for #(seq (get-sent-commits requests)) "the sync redo reaches update-file-v2"
                                         {:signal requests$}))
                  (check-auto-grow-sync-commits store @commits (get-sent-commits requests) local-group revision-group)
                  (rx/push! confirm$ 0)
                  (await (async/settle))
                  (t/is (not-any? #{confirm-rpc} @requests) "sync is not confirmed before the save ACK")
                  (let [[_ {:keys [revn vern]}] (first (filter #(= :update-file-v2 (first %)) @requests))]
                    (rx/push! ack$ (thp/save-response revn vern)))
                  (await (async/wait-for #(some #{confirm-rpc} @requests) "the save ACK confirms the library sync"
                                         {:signal requests$}))
                  (t/is (= [:update-file-v2 :update-file-library-sync-status] (mapv first @requests)))
                  (finally
                    (ptk/emit! store (dwsl/finalize-shape-layout))))))))
         (fn [_] (rx/take 1 ack$))))
      (finally
        (thw/teardown-wasm-mocks!)))))

(t/deftest ^:async auto-grow-sync-saves-its-nonlocal-revision-group-through-reflow
  (await (check-auto-grow-sync (uuid/next))))

(t/deftest ^:async auto-grow-sync-keeps-unknown-provenance-through-reflow
  (await (check-auto-grow-sync nil)))

(defn- ^:async check-remeasure-only-layout
  [provenance]
  (let [file-id     (uuid/next)
        page-id     (uuid/next)
        text-id     (uuid/next)
        local-group (uuid/next)
        content     (txt/change-text nil "Short")
        text        (cts/setup-shape {:id text-id :type :text :grow-type :auto-width :content content})
        change      (thp/set-attr page-id text-id :content (txt/change-text content "New library text"))
        changes     (merge {:redo-changes [change] :undo-group local-group} provenance)
        events      (#'dwl/sync-file-frontend-events file-id changes [] local-group page-id {text-id text} true)
        layouts     (await (async/->promise
                            (->> events
                                 (rx/filter (ptk/type? :layout/update))
                                 (rx/map deref)
                                 (rx/reduce conj []))))]
    (t/is (= [(merge {:page-id page-id :ids [text-id] :undo-group local-group} provenance)]
             layouts))))

(t/deftest ^:async remeasure-only-layout-keeps-an-explicitly-unknown-revision-group
  (await (check-remeasure-only-layout {:revision-undo-group nil})))

(t/deftest ^:async remeasure-only-layout-leaves-an-absent-revision-group-absent
  (await (check-remeasure-only-layout {})))

(t/deftest ^:async full-sync-tags-a-commit-with-both-component-and-color-redo
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id page-id lib-id lib-page] :as fixture}]
       (ptk/emit! store (change-opacity lib-page :main-child 1 0.5 {:file-id lib-id})
                  (dwl/sync-file file-id lib-id))
       (let [sent (await (flush-commits fixture 2))
             sync (first (filter #(= file-id (:file-id %)) sent))]
         (t/is (= [:derived/component-sync] (:tags sync)))
         (t/is (= 0.5 (thp/shape-attr store file-id page-id (cthi/id :copy-child) :opacity)))
         (t/is (= "#ff0000" (-> (thp/shape-attr store file-id page-id (cthi/id :colored) :fills)
                                first :fill-color))))))))

(t/deftest ^:async full-sync-with-only-color-redo-does-not-use-the-component-tag
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id page-id lib-id] :as fixture}]
       (ptk/emit! store (dwl/sync-file file-id lib-id))
       (let [sent (await (flush-commits fixture 1))]
         (t/is (= [[]] (mapv :tags sent)))
         (t/is (= "#ff0000" (-> (thp/shape-attr store file-id page-id (cthi/id :colored) :fills)
                                first :fill-color))))))))

(t/deftest ^:async updating-an-external-component-shares-the-group-but-not-the-tag
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id page-id lib-id commits] :as fixture}]
       (ptk/emit! store (change-opacity page-id :copy-child 1 0.5 {})
                  (dwl/update-component-sync (cthi/id :copy) lib-id))
       (await (async/wait-for #(= 0.5 (thp/shape-attr store file-id page-id (cthi/id :sibling-child) :opacity))
                              "the library edit reaches a second copy"))
       (let [sent   (await (flush-commits fixture 3))
             source (some #(when (and (= lib-id (:file-id %)) (empty? (:tags %))) %) sent)
             sync   (some #(when (= [:derived/component-sync] (:tags %)) %) sent)
             local  (some #(when (= (:commit-id sync) (:id %)) %) @commits)]
         (t/is (= file-id (:file-id sync)))
         (t/is (uuid? (:undo-group source)))
         (t/is (= (:undo-group source) (:undo-group sync) (:undo-group local)))
         (t/is (empty? (:tags local))))))))

(defn- with-local-components
  [scenario & [respond]]
  (let [run (^:async fn [{:keys [store file-id] :as fixture}]
              (let [file    (-> (cthf/sample-file nil :id file-id)
                                (ctho/add-simple-component :component :main :main-child
                                                           :child-params {:opacity 1}))
                    page-id (cthf/current-page-id file)]
                (ptk/emit! store (thp/open-file file-id page-id (:data file)))
                (await (scenario (assoc fixture :page-id page-id)))))]
    (if respond
      (with-library-persistence run respond)
      (with-library-persistence run))))

(defn- get-touch-commits
  [commits]
  (filterv #(= ::dwl/touch-component (:origin %)) @commits))

(t/deftest ^:async a-standalone-touch-does-not-claim-the-last-undo-group
  (await
   (with-local-components
     (^:async fn [{:keys [store page-id commits] :as fixture}]
       (let [group (uuid/next)]
         (ptk/emit! store (change-opacity page-id :main-child 1 0.5 {:undo-group group})
                    (dwl/touch-component (cthi/id :component)))
         (let [[source touch] (await (flush-commits fixture 2))
               [local] (get-touch-commits commits)]
           (t/is (= [group nil] (mapv :undo-group [source touch])))
           (t/is (= [:derived/touch-component] (:tags touch)))
           (t/is (= [group] (mapv :undo-group (get-in @store [:workspace-undo :items]))))
           (t/is (not= group (:undo-group local)))))))))

(t/deftest ^:async component-changed-touch-keeps-provenance-out-of-local-rollback
  (await
   (with-local-components
     (^:async fn [{:keys [store file-id page-id commits] :as fixture}]
       (let [group (uuid/next)]
         (ptk/emit! store (change-opacity page-id :main-child 1 0.5 {:undo-group group})
                    (dwl/component-changed (cthi/id :component) file-id group))
         (let [[source touch] (await (flush-commits fixture 2))
               [local] (get-touch-commits commits)]
           (t/is (= [group group] (mapv :undo-group [source touch])))
           (t/is (= [[] [:derived/touch-component]] (mapv :tags [source touch])))
           (t/is (not= group (:undo-group local)))
           (t/is (false? (:save-undo? local)))
           (t/is (= [group] (mapv :undo-group (get-in @store [:workspace-undo :items]))))
           (t/is (= 0.5 (thp/shape-attr store file-id page-id (cthi/id :main-child) :opacity))
                 "rejecting the touch does not revert the edit"))))
     (fn [{:keys [revn commits]}]
       (rx/of (thp/partial-rejection revn (:commit-id (peek commits))))))))

(t/deftest ^:async undo-and-redo-touches-follow-the-replay-commit-not-the-history-entry
  (await
   (with-local-components
     (^:async fn [{:keys [store page-id commits] :as fixture}]
       (let [group (uuid/next)]
         (ptk/emit! store (change-opacity page-id :main-child 1 0.5 {:undo-group group}))
         (await (flush-commits fixture 1))
         (ptk/emit! store (dwl/watch-component-changes) dwu/undo)
         (await (async/wait-for #(= 1 (count (get-touch-commits commits))) "the undo touches the component"))
         (let [[undo touch] (await (flush-commits fixture 2))]
           (t/is (= [:derived/touch-component] (:tags touch)))
           (t/is (= (:undo-group undo) (:undo-group touch)))
           (t/is (not= group (:undo-group touch))))
         (ptk/emit! store dwu/redo)
         (await (async/wait-for #(= 2 (count (get-touch-commits commits))) "the redo touches the component"))
         (let [[redo touch] (await (flush-commits fixture 2))]
           (t/is (= [:derived/touch-component] (:tags touch)))
           (t/is (= (:undo-group redo) (:undo-group touch)))
           (t/is (not= group (:undo-group touch))))
         (t/is (= [group] (mapv :undo-group (get-in @store [:workspace-undo :items])))))))))

(t/deftest ^:async touches-from-two-actions-still-deduplicate-without-claiming-either-group
  (await
   (with-local-components
     (^:async fn [{:keys [store page-id commits] :as fixture}]
       (ptk/emit! store (dwl/watch-component-changes)
                  (change-opacity page-id :main-child 1 0.5 {:save-undo? false
                                                             :revision-undo-group (uuid/next)})
                  (change-opacity page-id :main-child 0.5 0.75 {:save-undo? false
                                                                :revision-undo-group (uuid/next)}))
       (await (async/wait-for #(seq (get-touch-commits commits)) "the batch produces a touch"))
       (let [sent    (await (flush-commits fixture 3))
             touches (filter #(= [:derived/touch-component] (:tags %)) sent)]
         (t/is (= 1 (count touches)))
         (t/is (nil? (:undo-group (first touches))))
         (t/is (= [[(cthi/id :component)]]
                  (mapv #(mapv :id (:redo-changes %)) (get-touch-commits commits)))))))))
