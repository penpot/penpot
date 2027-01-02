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
   [app.common.logic.shapes :as cls]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.file :as ctf]
   [app.common.types.page :as ctp]
   [app.common.types.pages-list :as ctpl]
   [app.common.types.shape :as cts]
   [app.common.types.text :as txt]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.main-propagation :as dwmp]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.shape-layout :as dwsl]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.texts :as dwtx]
   [app.main.data.workspace.thumbnails :as dwt]
   [app.main.data.workspace.thumbnails-wasm :as dwt.wasm]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.versions :as versions]
   [app.main.data.workspace.wasm-text :as dwwt]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.api.fonts :as wasm.fonts]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.http :as http]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.tokens.helpers.state :as tohs]
   [okulary.core :as l]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(t/deftest ^:async unlink-saves-the-current-color-without-synchronizing-the-library
  (let [library-id (uuid/next)
        load-id    (uuid/next)
        page-id    (uuid/next)
        shape-id   (uuid/next)
        color-id   (uuid/next)
        original   {:fill-color "#123456" :fill-opacity 1
                    :fill-color-ref-file library-id :fill-color-ref-id color-id}
        detached   [{:fill-color "#123456" :fill-opacity 1}]]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (let [data    (-> (thp/file-data page-id shape-id "Linked color")
                           (assoc :id file-id)
                           (assoc-in [:pages-index page-id :objects shape-id :fills] [original]))
               library {:id library-id :library-of file-id :is-indirect false
                        :library-link-id [load-id library-id]
                        :data {:id library-id
                               :colors {color-id {:id color-id :name "Changed color" :color "#fedcba" :opacity 1}}}}]
           (ptk/emit! store (thp/open-file file-id page-id data)
                      #(-> %
                           (assoc :workspace-load-id load-id)
                           (assoc-in [:files library-id] library))
                      (dwl/unlink-file-from-library file-id library-id)
                      (dwl/sync-file file-id library-id))
           (await (async/wait-for-store store #(nil? (get-in @store [:files library-id]))
                                        "unlink removes the library before sync"))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests)
                                  "the unlink cleanup is saved" {:signal requests$}))
           (let [changes (into [] (comp (filter (comp #{:update-file-v2} first))
                                        (mapcat (comp :commits second))
                                        (mapcat :changes))
                               @requests)
                 fills   (->> changes
                              (filter #(= shape-id (:id %)))
                              (mapcat :operations)
                              (filter #(= :fills (:attr %)))
                              (mapv :val))]
             (t/is (= detached (thp/shape-attr store file-id page-id shape-id :fills)))
             (t/is (= [detached] fills))
             (t/is (not-any? (comp #{:update-file-library-sync-status} first) @requests)))))
       (fn [cmd {:keys [revn vern]}]
         (rx/observe-on :asap
                        (rx/of (case cmd
                                 :unlink-file-from-library nil
                                 :get-file-libraries []
                                 :update-file-v2 (thp/save-response revn vern)))))))))

(t/deftest ^:async follow-up-receives-the-published-commit
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             events   (atom [])
             changes  {:redo-changes [(thp/rename page-id shape-id "Changed")]
                       :undo-changes [(thp/rename page-id shape-id "Original")]}
             sub      (->> (ptk/input-stream store)
                           (rx/filter dch/commit?)
                           (rx/subs! #(swap! events conj [:commit (:id @%)])))]
         (try
           (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Original"))
                      (dwmp/commit-with-follow-up
                       changes
                       (fn [commit]
                         (swap! events conj [:follow-up (:id commit)])
                         (rx/empty))))
           (await (async/wait-for #(= 2 (count @events)) "the commit and its follow-up run"))
           (let [[[first-kind commit-id] [second-kind follow-up-id]] @events]
             (t/is (= [:commit :follow-up] [first-kind second-kind]))
             (t/is (and (uuid? commit-id) (= commit-id follow-up-id))))
           (t/is (= "Changed" (thp/shape-name store file-id page-id shape-id)))
           (finally
             (rx/dispose! sub))))))))

(t/deftest ^:async local-validation-refuses-the-follow-up
  (let [errors (atom [])]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store]}]
         (let [page-id  (uuid/next)
               shape-id (uuid/next)
               data     (-> (thp/file-data page-id shape-id "Original")
                            (assoc :id file-id)
                            (update-in [:pages-index page-id :objects uuid/zero :shapes]
                                       conj (uuid/next)))
               outcomes (atom [])
               changes  {:redo-changes [(thp/rename page-id shape-id "Changed")
                                        {:type :validate-shapes :page-id page-id
                                         :shape-ids [uuid/zero] :context "test"}]
                         :undo-changes [(thp/rename page-id shape-id "Original")]}]
           (ptk/emit! store (thp/open-file file-id page-id data)
                      (dwmp/commit-with-follow-up
                       changes
                       (fn [_] (swap! outcomes conj :follow-up) (rx/empty))
                       (fn [] (swap! outcomes conj :refused) (rx/empty))))
           (await (async/wait-for #(seq @outcomes) "the failed attempt is resolved"))
           (t/is (= [:refused] @outcomes))
           (t/is (= :referential-integrity (some-> (first @errors) ex-data :code)))
           (t/is (= "Original" (thp/shape-name store file-id page-id shape-id)))))
       nil
       #(swap! errors conj %)))))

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
   (with-library-persistence
     scenario
     (fn [cmd params]
       (if (= cmd :update-file-v2)
         (rx/observe-on :asap (respond params))
         (rx/of nil)))
     nil))
  ([scenario respond on-error]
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
     respond
     on-error)))

(defn- external-library-scenario
  [scenario]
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
      (await (scenario (assoc fixture :page-id page-id :lib-id lib-id :lib-page lib-page))))))

(defn- with-external-library
  ([scenario]
   (with-library-persistence (external-library-scenario scenario)))
  ([scenario respond]
   (with-library-persistence (external-library-scenario scenario) respond)))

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

(t/deftest ^:async a-component-sync-leaves-the-library-to-sync
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id lib-id lib-page requests] :as fixture}]
       (let [timer rx/timer]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [& args] (if (= [3000] args) (rx/of 0) (apply timer args))))}
            (ptk/emit! store (change-opacity lib-page :main-child 1 0.5 {:file-id lib-id})
                       (dwl/sync-file file-id lib-id :components (cthi/id :component)))
            (let [sent (await (flush-commits fixture 2))]
              (t/is (some #(and (= file-id (:file-id %))
                                (= [:derived/component-sync] (:tags %)))
                          sent)))
            (await (async/settle))
            (t/is (not-any? #(= :update-file-library-sync-status (first %)) @requests))
            (t/is (= synced-at (get-in @store [:files lib-id :synced-at]))))))))))

(defn- get-history
  [store]
  (:workspace-undo @store))

(defn- ^:async with-delayed-component-propagation
  "Holds the real launch event until the scenario releases it."
  [scenario]
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id page-id lib-id lib-page commits] :as fixture}]
       (let [group    (uuid/next)
             other-id (uuid/next)
             other    (ctp/make-empty-page {:id other-id :name "Other"})
             opacity  #(mapv (fn [[id page shape]]
                               (thp/shape-attr store id page (cthi/id shape) :opacity))
                             [[lib-id lib-page :main-child] [file-id page-id :copy-child]])
             name     #(:name (dsh/lookup-page @store file-id other-id))
             launch   (atom nil)]
         (ptk/emit! store #(update-in % [:files file-id :data] ctpl/add-page other)
                    (change-opacity lib-page :main-child 1 0.5 {:file-id lib-id :undo-group group}))
         (await (async/wait-for-store store #(= 0 (:index (get-history store))) "the source action is in history"))
         (->> (ptk/watch (dwl/components-changed #{(cthi/id :component)} lib-id group) @store (rx/empty))
              (rx/filter (ptk/type? ::dwl/launch-components-sync))
              (rx/subs! #(reset! launch %)))
         (t/is (some? @launch))
         (let [source-id (:id (first @commits))]
           (await (scenario (assoc fixture :group group :other-id other-id :launch @launch
                                   :opacity opacity :name name :source-id source-id)))))))))

(t/deftest ^:async delayed-component-propagation-joins-its-source-not-an-independent-edit
  (await
   (with-delayed-component-propagation
     (^:async fn [{:keys [store other-id launch opacity name group] :as fixture}]
       (let [source-row (get-in (get-history store) [:items 0 :history-id])]
         (ptk/emit! store (dwpg/rename-page other-id "Independent") launch)
         (await (async/wait-for-store store #(= [0.5 0.5] (opacity)) "the copy received the delayed edit"))
         (let [sent (await (flush-commits fixture 3))
               row  (get-in (get-history store) [:items 1 :history-id])]
           (t/is (= "Independent" (name)))
           (t/is (= 2 (count (:items (get-history store)))))
           (t/is (= 2 (count (filter #(= group (:undo-group %)) sent))))
           (ptk/emit! store dwu/undo)
           (await (async/settle))
           (t/is (= "Other" (name)))
           (t/is (= [0.5 0.5] (opacity)) "undo removes only the interleaved rename")
           (ptk/emit! store dwu/undo)
           (await (async/settle))
           (t/is (= [1 1] (opacity)) "undo reverts both sides of component sync")
           (ptk/emit! store dwu/redo)
           (await (async/settle))
           (t/is (= [0.5 0.5] (opacity)))
           (t/is (= "Other" (name)))
           (ptk/emit! store dwu/redo)
           (await (async/settle))
           (t/is (= "Independent" (name)))
           (ptk/emit! store (dwu/undo-to-index -1))
           (await (async/settle))
           (ptk/emit! store (dwu/undo-to-index 0 source-row))
           (await (async/settle))
           (t/is (= [0.5 0.5] (opacity)) "History restores the whole source action")
           (t/is (= "Other" (name)))
           (ptk/emit! store (dwu/undo-to-index 1 row))
           (await (async/settle))
           (t/is (= "Independent" (name)))))))))

(t/deftest ^:async overlapping-delayed-component-propagation-keeps-data-and-queued-commit-identities
  (await
   (with-delayed-component-propagation
     (^:async fn [{:keys [store page-id other-id group launch opacity name source-id commits] :as fixture}]
       (let [edit-group (uuid/next)
             edit       (fn [value]
                          (assoc-in (thp/set-attr page-id (cthi/id :copy-child) :opacity value)
                                    [:operations 0 :ignore-touched] true))]
         (ptk/emit! store (dwpg/rename-page other-id "Independent")
                    (dch/commit-changes {:undo-group edit-group
                                         :redo-changes [(edit 0.8)] :undo-changes [(edit 1)]}))
         (await (async/wait-for-store store #(= [0.5 0.8] (opacity)) "the intermediate copy edit lands"))
         (ptk/emit! store launch)
         (await (async/wait-for-store store #(= [0.5 0.5] (opacity)) "the delayed copy edit still lands"))
         (let [sent (await (flush-commits fixture 4))]
           (t/is (= 1 (count (:items (get-history store)))))
           (t/is (= "Independent" (name)))
           (t/is (= #{source-id (:id (last @commits))}
                    (into #{} (keep #(when (= group (:undo-group %)) (:commit-id %))) sent)))
           (t/is (= (:id (some #(when (= edit-group (:undo-group %)) %) @commits))
                    (:commit-id (some #(when (= edit-group (:undo-group %)) %) sent)))))
         (ptk/emit! store dwu/undo)
         (await (async/settle))
         (t/is (= "Other" (name)))
         (t/is (= [0.5 0.5] (opacity)))
         (ptk/emit! store dwu/undo)
         (await (async/settle))
         (t/is (= [0.5 0.5] (opacity)) "no unsafe inverse survives"))))))

(t/deftest ^:async a-delayed-component-propagation-does-not-resurrect-its-undone-source
  (await
   (with-delayed-component-propagation
     (^:async fn [{:keys [store lib-id lib-page group launch opacity] :as fixture}]
       (ptk/emit! store dwu/undo)
       (await (async/wait-for-store store #(= -1 (:index (get-history store))) "the source is in the redo suffix"))
       ;; Another accepted change without history makes the launch produce real redo.
       (ptk/emit! store (change-opacity lib-page :main-child 1 0.75 {:file-id lib-id :save-undo? false}) launch)
       (await (async/wait-for-store store #(= [0.75 0.75] (opacity)) "the old launch reaches the copy"))
       (let [sent (await (flush-commits fixture 4))]
         (t/is (= 2 (count (filter #(= group (:undo-group %)) sent))))
         (t/is (empty? (:items (get-history store))))
         (t/is (= -1 (:index (get-history store)))))))))

(t/deftest ^:async a-delayed-component-propagation-does-not-resurrect-its-invalidated-source
  (await
   (with-delayed-component-propagation
     (^:async fn [{:keys [store lib-id other-id group launch opacity name] :as fixture}]
       ;; Exercise history invalidation independently of stale-source admission.
       (ptk/emit! store #(dwu/forget-other-file-versions % lib-id 1)
                  (dwpg/rename-page other-id "Independent") launch)
       (await (async/wait-for-store store #(= [0.5 0.5] (opacity)) "the admitted data reaches the copy"))
       (let [sent (await (flush-commits fixture 3))]
         (t/is (= 2 (count (filter #(= group (:undo-group %)) sent))))
         (t/is (= 1 (count (:items (get-history store)))))
         (t/is (= "Independent" (name))))
       (ptk/emit! store dwu/undo)
       (await (async/settle))
       (t/is (= "Other" (name)))
       (t/is (= [0.5 0.5] (opacity)))))))

(t/deftest ^:async directed-component-sync-with-no-redo-does-not-save
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id lib-id requests]}]
       (ptk/emit! store (dwl/sync-file file-id lib-id :components (cthi/id :component))
                  ::dps/force-persist)
       (await (async/settle))
       (t/is (empty? (get-sent-commits requests)))))))

(defn- ^:async check-manual-sync-other-page-layout
  [scenario]
  (thw/setup-wasm-mocks!)
  (try
    (await
     (with-external-library
       (^:async fn [{:keys [store file-id page-id lib-id lib-page commits requests]}]
         (let [child-id    (cthi/id :copy-child)
               original-x  (thp/shape-attr store file-id page-id child-id :x)
               batch$      (rx/subject)
               answer$     (rx/subject)
               asks        (atom [])
               buffer-time rx/buffer-time
               block       #(assoc-in % [:workspace-versions :restore]
                                      {:phase :draining
                                       :opening (select-keys % [:current-file-id :workspace-load-id])})]
           (await
            (mock/with-mocks*
              {mw/instance    (js-obj)
               mw/ask!        (mock/stub (fn [{:keys [cmd] :as message}]
                                           (if (= cmd :layout/propagate-modifiers)
                                             (do (swap! asks conj message)
                                                 (rx/take 1 answer$))
                                             (rx/empty))))
               rx/buffer-time (mock/stub (fn [ms signals]
                                           (if (= ms 100)
                                             (rx/buffer-until batch$ signals)
                                             (buffer-time ms signals))))}
              (try
                (ptk/emit! store
                           #(-> %
                                (assoc :current-page-id (uuid/next) :workspace-load-id (uuid/next))
                                (update :features (fnil conj #{}) "render-wasm/v1"))
                           (change-opacity lib-page :main-child 1 0.5 {:file-id lib-id})
                           (dwsl/initialize-shape-layout))
                (case scenario
                  :blocked (ptk/emit! store block)
                  :refused (ptk/emit! store #(assoc-in % [:workspace-global :preview-id] (uuid/next)))
                  nil)
                (ptk/emit! store (dwl/sync-file file-id lib-id))

                (if (#{:blocked :refused} scenario)
                  (do
                    (ptk/emit! store #(-> %
                                          (update :workspace-versions dissoc :restore)
                                          (update :workspace-global dissoc :preview-id)))
                    (rx/push! batch$ :flush)
                    (await (async/settle))
                    (t/is (= synced-at (get-in @store [:files lib-id :synced-at])))
                    (t/is (empty? @asks))
                    (t/is (= [lib-id] (mapv :file-id @commits)))
                    (t/is (not-any? #(= :update-file-library-sync-status (first %)) @requests)))

                  (do
                    (t/is (= 0.5 (thp/shape-attr store file-id page-id child-id :opacity)))
                    (ptk/emit! store block)
                    (rx/push! batch$ :flush)
                    (await (async/wait-for #(seq @asks) "the sync layout reaches the worker"))
                    (t/is (= 1 (count @asks)))
                    (t/is (wrf/layout-worker-pending?))
                    (when (= :stale scenario)
                      (ptk/emit! store #(-> %
                                            (update-in [:files file-id :vern] inc)
                                            (update :workspace-versions dissoc :restore))))
                    (rx/push! answer$ {:transforms {child-id (gmt/translate-matrix (gpt/point 10 0))}})
                    (await (async/wait-for #(not (wrf/layout-worker-pending?)) "the sync layout task finishes"))
                    (t/is (not (wrf/layout-worker-pending?)))
                    (t/is (= (cond-> original-x (not= :stale scenario) (+ 10))
                             (thp/shape-attr store file-id page-id child-id :x)))))
                (finally
                  (ptk/emit! store (dwsl/finalize-shape-layout)
                             (ptk/data-event ::dw/finalize-workspace))))))))))
    (finally
      (thw/teardown-wasm-mocks!))))

(t/deftest ^:async a-manual-sync-carries-its-other-page-reflow-into-the-drain
  (await (check-manual-sync-other-page-layout :drain)))

(t/deftest ^:async a-manual-sync-blocked-at-start-does-not-schedule-layout
  (await (check-manual-sync-other-page-layout :blocked)))

(t/deftest ^:async refusing-a-manual-sync-commit-does-not-mark-the-library-as-synced
  (await (check-manual-sync-other-page-layout :refused)))

(t/deftest ^:async a-manual-sync-worker-cannot-apply-to-a-replaced-base
  (await (check-manual-sync-other-page-layout :stale)))

(defn- ^:async sync-layout-history
  [{:keys [restore-library independent-edit]}]
  (thw/setup-wasm-mocks!)
  (try
    (await
     (with-external-library
       (^:async fn [{:keys [store file-id page-id lib-id lib-page commits requests] :as fixture}]
         (let [child-id (cthi/id :copy-child)
               original-lib (get-in @store [:files lib-id])
               restored-lib (assoc original-lib :vern 1 :revn 10)
               load-id (uuid/next)
               other-id (uuid/next)
               other (ctp/make-empty-page {:id other-id :name "Other"})
               group (uuid/next)
               revision-group (uuid/next)
               worker-reply (rx/subject)
               flush-layout (rx/subject)
               asks (atom [])
               buffer-time rx/buffer-time
               cmd! rp/cmd!
               pos-x #(thp/shape-attr store file-id page-id child-id :x)]
           (await
            (mock/with-mocks*
              {mw/instance (js-obj)
               mw/ask! (mock/stub (fn [{:keys [cmd] :as message}]
                                    (if (= :layout/propagate-modifiers cmd)
                                      (do (swap! asks conj message) (rx/take 1 worker-reply))
                                      (rx/empty))))
               rp/cmd! (mock/stub (fn [cmd params]
                                    (if (= :get-file cmd)
                                      (rx/of restored-lib)
                                      (cmd! cmd params))))
               rx/buffer-time (mock/stub (fn [ms signals]
                                           (if (= ms 100)
                                             (rx/buffer-until flush-layout signals)
                                             (buffer-time ms signals))))}
              (try
                (ptk/emit! store #(-> %
                                      (assoc :current-page-id other-id :workspace-load-id load-id)
                                      (update-in [:files file-id :data] ctpl/add-page other)
                                      (assoc-in [:files lib-id :library-link-id] [load-id (uuid/next)]))
                           (change-opacity lib-page :main-child 1 0.5 {:file-id lib-id}))
                (await (flush-commits fixture 1))
                (ptk/emit! store #(update % :features (fnil conj #{}) "render-wasm/v1")
                           (dwsl/initialize-shape-layout)
                           (dwl/sync-file file-id lib-id :components (cthi/id :component)
                                          group {:revision-undo-group revision-group}))
                (rx/push! flush-layout :sync)
                (await (async/wait-for #(seq @asks) "the sync layout reaches the worker"))
                (t/is (= 1 (count @asks)))
                (t/is (wrf/layout-worker-pending?))
                (when independent-edit
                  (ptk/emit! store (dwpg/rename-page other-id "Independent")))
                (when restore-library
                  (ptk/emit! store (dps/reconcile-restored-library {:file-id lib-id :vern 1 :revn 10}))
                  (await (async/wait-for-store store #(= 1 (get-in @store [:files lib-id :vern]))
                                               "the library can restore while its layout is pending")))
                (let [before (pos-x)]
                  (rx/push! worker-reply {:transforms {child-id (gmt/translate-matrix (gpt/point 10 0))}})
                  (await (async/wait-for #(not (wrf/layout-worker-pending?)) "the sync layout task finishes"))
                  (t/is (not (wrf/layout-worker-pending?)))
                  (t/is (= (+ before 10) (pos-x)))
                  (ptk/emit! store ::dps/force-persist)
                  (await (async/wait-for #(some (comp (partial some #{:derived/reflow}) :tags) (get-sent-commits requests))
                                         "the worker's edit reaches persistence"))
                  (let [layout (last (filter (comp :derived/reflow :revision-tags) @commits))]
                    (t/is (= group (:undo-group layout)))
                    (t/is (= revision-group (:revision-undo-group layout))))
                  (when restore-library
                    (t/is (= (if independent-edit 1 0) (count (:items (get-history store))))))
                  (when independent-edit
                    (ptk/emit! store dwu/undo)
                    (await (async/settle))
                    (t/is (= "Other" (:name (dsh/lookup-page @store file-id other-id))))
                    (t/is (= (+ before 10) (pos-x)) "undoing the rename must not undo layout")))
                (finally
                  (ptk/emit! store (dwsl/finalize-shape-layout)
                             (ptk/data-event ::dw/finalize-workspace))))))))))
    (finally
      (thw/teardown-wasm-mocks!))))

(t/deftest ^:async a-manual-sync-layout-keeps-its-local-group-after-an-independent-edit
  (await (sync-layout-history {:independent-edit true})))

(t/deftest ^:async a-library-restore-does-not-stack-invalidated-layout-on-a-surviving-edit
  (await (sync-layout-history {:restore-library true :independent-edit true})))

(t/deftest ^:async a-library-restore-does-not-recreate-an-empty-history-with-invalidated-layout
  (await (sync-layout-history {:restore-library true})))

(defn- check-auto-grow-sync-commits
  [store commits sent local-group revision-group tags origin-applied?]
  (let [undo-items (get-in @store [:workspace-undo :items])
        derived    (filterv (comp seq :revision-tags) commits)
        sent-redo  (filterv (comp seq :tags) sent)]
    (t/is (= (mapv hash-set tags) (mapv :revision-tags derived)))
    (t/is (= (repeat (count tags) {:revision-undo-group revision-group})
             (map #(select-keys % [:revision-undo-group]) derived)))
    (t/is (= (repeat (count tags) local-group) (map :undo-group derived)))
    (t/is (= (count tags) (count (into #{} (map :id) derived))))
    (t/is (true? (:skip-component-sync? (second derived))))
    (t/is (= (mapv vector tags) (mapv :tags sent-redo)))
    (t/is (= (repeat (count tags) {:undo-group revision-group})
             (map #(select-keys % [:undo-group]) sent-redo)))
    (t/is (= (mapv (juxt :id :redo-changes) commits)
             (mapv (juxt :commit-id :changes) sent)))
    (t/is (= (when origin-applied? (seq (mapcat :redo-changes derived)))
             (seq (mapcat :redo-changes (filter #(= local-group (:undo-group %)) undo-items)))))))

(defn- ^:async check-auto-grow-sync-history
  [store text other-name old-content new-content]
  (let [items         (:items (get-history store))
        [sync rename] (map :history-id items)
        index         #(:index (get-history store))]
    (t/is (= 2 (count items)))
    (ptk/emit! store dwu/undo)
    (await (async/wait-for-store store #(= 0 (index)) "undo first removes the independent rename"))
    (t/is (= "Other" (other-name)))
    (t/is (= [new-content 100] (text)))
    (ptk/emit! store dwu/undo)
    (await (async/wait-for-store store #(= -1 (index)) "undo then removes sync and text size together"))
    (t/is (= [old-content 50] (text)))
    (ptk/emit! store dwu/redo)
    (await (async/wait-for-store store #(= 0 (index)) "redo restores text content and size together"))
    (t/is (= [new-content 100] (text)))
    (t/is (= "Other" (other-name)))
    (ptk/emit! store (dwu/undo-to-index 1 rename))
    (await (async/wait-for-store store #(= 1 (index)) "History reaches the independent edit by identity"))
    (t/is (= "Independent" (other-name)))
    (ptk/emit! store (dwu/undo-to-index 0 sync))
    (await (async/wait-for-store store #(= 0 (index)) "History also reaches the whole sync by identity"))
    (t/is (= [new-content 100] (text)))
    (t/is (= "Other" (other-name)))))

(defn- ^:async check-auto-grow-sync
  [revision-group scenario]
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
                                                 (assoc cls/initial-flex-layout
                                                        :layout-padding {:p1 0 :p2 12 :p3 0 :p4 12}))
                                 (cths/add-sample-shape :main-text :type :text :parent-label :main-board
                                                        :grow-type :auto-width :width 50 :height 20
                                                        :content old-content)
                                 (cthc/make-component :text-component :main-board))
                 file        (-> (cthf/sample-file nil :id file-id :page-label :design)
                                 (cthf/add-sample-page :other :name "Other")
                                 (cthf/switch-to-page :design)
                                 (cthc/instantiate-component :text-component :copy-board
                                                             {:library library :children-labels [:copy-text]})
                                 (cths/add-sample-shape :draft :type :rect :name "Draft"))
                 library     (cths/update-shape library :main-text :content new-content)
                 lib-id      (:id library)
                 page-id     (cthf/current-page-id file)
                 copy-id     (cthi/id :copy-text)
                 board-id    (cthi/id :copy-board)
                 other-id    (cthi/id :other)
                 draft-id    (cthi/id :draft)
                 load-id     (uuid/next)
                 original-x  (:x (cths/get-shape file :copy-text))
                 local-group (uuid/next)
                 token-group (uuid/next)
                 layout$     (rx/subject)
                 measure$    (rx/subject)
                 confirm$    (rx/subject)
                 propagate   wasm.api/propagate-modifiers
                 buffer-time rx/buffer-time
                 debounce    rx/debounce
                 timer       rx/timer
                 cmd         rp/cmd!
                 get-attr    (partial thp/shape-attr store file-id page-id copy-id)
                 text        #(mapv get-attr [:content :width])
                 other-name  #(:name (dsh/lookup-page @store file-id other-id))
                 confirm-rpc [:update-file-library-sync-status {:file-id file-id :library-id lib-id}]]
             (await
              (mock/with-mocks*
                {wasm.api/propagate-modifiers
                 (fn [entries snap-pixel? snap-ignore-axis]
                   ;; The resize uses the requested transform; layout moves the text in its board.
                   (if (some #(= board-id (first %)) entries)
                     (if (= scenario :layout)
                       [[copy-id (gmt/translate-matrix (gpt/point 12 0))]]
                       [])
                     (propagate entries snap-pixel? snap-ignore-axis)))
                 rx/debounce
                 (mock/stub (fn [ms events]
                              (if (= ms dwwt/debounce-resize-text-time)
                                (rx/buffer-until measure$ events)
                                (debounce ms events))))
                 rx/buffer-time
                 (mock/stub (fn [ms events]
                              (if (= 100 ms)
                                (rx/buffer-until layout$ events)
                                (buffer-time ms events))))
                 rx/timer
                 (mock/stub (fn [& args]
                              (if (= [3000] args)
                                (rx/take 1 confirm$)
                                (apply timer args))))
                 rp/cmd!
                 (mock/stub (fn [method params]
                              (if (= :get-file method)
                                (rx/of (assoc library :vern 1 :revn 10))
                                (cmd method params))))}
                (try
                  (ptk/emit! store
                             (thp/open-file-with-library file-id lib-id page-id (:data file) (:data library))
                             #(-> %
                                  (assoc :workspace-load-id load-id)
                                  (update :features (fnil conj #{}) "render-wasm/v1")
                                  (update-in [:files lib-id] assoc :library-of file-id :synced-at synced-at
                                             :library-link-id [load-id (uuid/next)]))
                             (when-not (= :buffer scenario) (dwsl/initialize-shape-layout))
                             (dwl/sync-file file-id lib-id nil nil local-group {:revision-undo-group revision-group}))
                  (await (async/wait-for-store store #(= [new-content 50] (text))
                                               "the sync commit installs content before measurement"))
                  (t/is (wrf/pending?))
                  (when (contains? #{:delayed :restored} scenario)
                    (ptk/emit! store (dwpg/rename-page other-id "Independent"))
                    (await (async/wait-for-store store #(= "Independent" (other-name))
                                                 "an independent edit lands before measurement")))
                  (when (= :restored scenario)
                    (ptk/emit! store (dps/reconcile-restored-library {:file-id lib-id :vern 1 :revn 10}))
                    (await (async/wait-for-store store #(= 1 (get-in @store [:files lib-id :vern]))
                                                 "the origin disappears after the library restore")))
                  (when (= :stale scenario)
                    (ptk/emit! store #(assoc % :workspace-load-id (uuid/next))))
                  (when (= :buffer scenario)
                    (ptk/emit! store (dwsh/update-shapes-buffer-start {:undo-group token-group})
                               (dwsh/update-shapes [draft-id] #(assoc % :name "Buffered"))))
                  ;; The WASM fixture measures text at 100x20. No layout edit
                  ;; is needed for the delayed geometry to enter History.
                  (rx/push! measure$ :measure)
                  (when (= :buffer scenario)
                    (await (async/settle))
                    (t/is (= [new-content 50] (text)))
                    (t/is (= 1 (count @commits)) "measurement did not join the draft")
                    (t/is (wrf/pending?) "waiting for the buffer does not settle reflow")
                    (ptk/emit! store (dwsh/update-shapes-buffer-stop)))
                  (if (= :stale scenario)
                    (do
                      (rx/push! layout$ :reflow)
                      (await (async/wait-for #(not (wrf/pending?)) "stale resize releases reflow"))
                      (t/is (= [new-content 50] (text)))
                      (t/is (= 1 (count @commits))))
                    (do
                      (await (async/wait-for-store store #(= [new-content 100] (text))
                                                   "the synced text resizes"))
                      (rx/push! layout$ :reflow)
                      (when (= :layout scenario)
                        (await (async/wait-for-store store #(= (+ original-x 12) (get-attr :x))
                                                     "layout moves the synced text")))
                      (ptk/emit! store ::dps/force-persist)
                      (await (async/wait-for #(seq (get-sent-commits requests))
                                             "the sync redo reaches update-file-v2" {:signal requests$}))
                      (check-auto-grow-sync-commits store @commits (get-sent-commits requests)
                                                    local-group revision-group
                                                    (cond-> [:derived/component-sync :derived/text-resize]
                                                      (= :layout scenario) (conj :derived/reflow))
                                                    (not= :restored scenario))
                      (rx/push! confirm$ 0)
                      (await (async/settle))
                      (t/is (not-any? #{confirm-rpc} @requests) "sync is not confirmed before the save ACK")
                      (let [[_ {:keys [revn vern]}] (first (filter #(= :update-file-v2 (first %)) @requests))]
                        (rx/push! ack$ (thp/save-response revn vern)))
                      (await (async/wait-for #(some #{confirm-rpc} @requests)
                                             "the save ACK confirms the library sync" {:signal requests$}))
                      (case scenario
                        :delayed (await (check-auto-grow-sync-history store text other-name old-content new-content))
                        :restored (do
                                    (t/is (= 1 (count (:items (get-history store)))))
                                    (ptk/emit! store dwu/undo)
                                    (await (async/wait-for-store store #(= "Other" (other-name))
                                                                 "the independent action can still be undone"))
                                    (t/is (= [new-content 100] (text))))
                        :buffer (do
                                  (t/is (not (wrf/pending?)))
                                  (t/is (= [local-group token-group] (mapv :undo-group (:items (get-history store))))))
                        :layout (t/is (= [:update-file-v2 :update-file-library-sync-status] (mapv first @requests))))))
                  (finally
                    (ptk/emit! store (dwsl/finalize-shape-layout))))))))
         (fn [_] (rx/take 1 ack$))))
      (finally
        (thw/teardown-wasm-mocks!)))))

(t/deftest ^:async auto-grow-sync-saves-its-nonlocal-revision-group-through-reflow
  (await (check-auto-grow-sync (uuid/next) :layout)))

(t/deftest ^:async auto-grow-sync-measurement-joins-its-origin-across-an-independent-edit
  (await (check-auto-grow-sync (uuid/next) :delayed)))

(t/deftest ^:async delayed-auto-grow-sync-keeps-an-explicitly-unknown-revision-group
  (await (check-auto-grow-sync nil :delayed)))

(t/deftest ^:async auto-grow-sync-measurement-does-not-recreate-an-invalidated-origin
  (await (check-auto-grow-sync (uuid/next) :restored)))

(t/deftest ^:async auto-grow-sync-measurement-discards-a-replaced-opening
  (await (check-auto-grow-sync (uuid/next) :stale)))

(t/deftest ^:async auto-grow-sync-measurement-waits-outside-a-later-shape-buffer
  (await (check-auto-grow-sync (uuid/next) :buffer)))

(defn- ^:async check-coalesced-auto-grow-sync
  [overlap?]
  (thw/setup-wasm-mocks!)
  (try
    (await
     (with-library-persistence
       (^:async fn [{:keys [store file-id commits requests requests$]}]
         (let [old       (txt/change-text nil "Short")
               first     (txt/change-text old "First sync")
               final     (txt/change-text old "Second sync")
               library   (-> (cthf/sample-file :text-library)
                             (ctho/add-simple-component :component-a :main-a :text-a
                                                        :child-params {:type :text :grow-type :auto-width
                                                                       :width 50 :height 20 :content old})
                             (ctho/add-simple-component :component-b :main-b :text-b
                                                        :child-params {:type :text :grow-type :auto-width
                                                                       :width 50 :height 20 :content old}))
               file      (-> (cthf/sample-file nil :id file-id :page-label :design)
                             (cthc/instantiate-component :component-a :copy-a :library library
                                                         :children-labels [:copy-text-a])
                             (cthc/instantiate-component :component-b :copy-b :library library
                                                         :children-labels [:copy-text-b])
                             (cths/add-sample-shape :unowned :type :text :grow-type :auto-width
                                                    :width 50 :height 20 :content old)
                             (cthf/add-sample-page :other :name "Other"))
               library   (cths/update-shape library :text-a :content first)
               lib-id    (:id library)
               lib-page  (cthf/current-page-id library)
               page-id   (cthi/id :design)
               other-id  (cthi/id :other)
               first-id  (cthi/id :copy-text-a)
               second-id (if overlap? first-id (cthi/id :copy-text-b))
               unowned   (cthi/id :unowned)
               group-a   (uuid/next)
               group-b   (uuid/next)
               rev-a     (uuid/next)
               rev-b     (uuid/next)
               rev-other (uuid/next)
               measure$  (rx/subject)
               confirm$  (rx/subject)
               font-ready (atom (not overlap?))
               debounce  rx/debounce
               timer     rx/timer
               get-attr  (partial thp/shape-attr store file-id page-id)
               resize?   (comp :derived/text-resize :revision-tags)
               other     #(:name (dsh/lookup-page @store file-id other-id))]
           (await
            (mock/with-mocks*
              {rx/debounce (mock/stub (fn [ms events]
                                        (if (= ms dwwt/debounce-resize-text-time)
                                          (rx/buffer-until measure$ events)
                                          (debounce ms events))))
               wasm.fonts/get-content-fonts (mock/stub (fn [content]
                                                         (when (= final content) [{:font-id "sourcesanspro"}])))
               wasm.fonts/font-ready? (mock/stub (fn [_] @font-ready))
               rx/timer    (mock/stub (fn [& args]
                                        (if (= [3000] args) (rx/take 1 confirm$) (apply timer args))))}
              (ptk/emit! store (thp/open-file-with-library file-id lib-id page-id (:data file) (:data library))
                         #(-> %
                              (assoc :workspace-load-id (uuid/next))
                              (update :features (fnil conj #{}) "render-wasm/v1")
                              (update-in [:files lib-id] assoc :library-of file-id :synced-at synced-at))
                         (dwl/sync-file file-id lib-id :components (cthi/id :component-a) group-a
                                        {:revision-undo-group rev-a}))
              (await (async/wait-for-store store #(= first (get-attr first-id :content)) "A changes the text"))
              (ptk/emit! store (dwpg/rename-page other-id "Independent")
                         (dch/rebase-commits lib-id {:remote [(thp/set-attr lib-page
                                                                            (cthi/id (if overlap? :text-a :text-b))
                                                                            :content final)]})
                         (dwl/sync-file file-id lib-id :components (cthi/id (if overlap? :component-a :component-b))
                                        group-b {:revision-undo-group rev-b})
                         (dwwt/resize-wasm-text-all [unowned]
                                                    {:save-undo? false :revision-undo-group rev-other}))
              (await (async/wait-for-store store #(= final (get-attr second-id :content)) "B changes the text"))
              (let [before @commits
                    items  (:items (get-history store))
                    keep   (:history-id (second items))]
                (t/is (= 3 (count before)))
                (t/is (= 3 (count items)))
                (rx/push! measure$ :measure)
                (when overlap?
                  (await (async/wait-for-store store #(= 100 (get-attr unowned :width))
                                               "unrelated text can resize while the copy awaits a font"))
                  (t/is (= 50 (get-attr first-id :width)) "A cannot measure B's text before its font is ready")
                  (t/is (wrf/pending?))
                  (reset! font-ready true))
                (await (async/wait-for-store store #(every? (fn [id] (= 100 (get-attr id :width)))
                                                            [first-id second-id unowned])
                                             "every requested shape resizes"))
                (let [resizes (filterv resize? @commits)
                      by-id   (into {} (mapcat (fn [commit]
                                                 (map #(vector (:id %) commit) (filter :id (:redo-changes commit)))))
                                    resizes)
                      a       (get by-id first-id)
                      b       (get by-id second-id)
                      legacy  (get by-id unowned)]
                  (t/is (= (if overlap? 2 3) (count resizes)))
                  (t/is (= rev-other (:revision-undo-group legacy)))
                  (t/is (not (contains? #{group-a group-b} (:undo-group legacy))))
                  (if overlap?
                    (do
                      (t/is (not (contains? #{group-a group-b} (:undo-group a))))
                      (t/is (= {:revision-undo-group nil} (select-keys a [:revision-undo-group])))
                      (t/is (= [keep] (mapv :history-id (:items (get-history store))))))
                    (do
                      (t/is (= [group-a rev-a] ((juxt :undo-group :revision-undo-group) a)))
                      (t/is (= [group-b rev-b] ((juxt :undo-group :revision-undo-group) b)))
                      (t/is (= (mapv :history-id items) (mapv :history-id (:items (get-history store)))))))
                  (ptk/emit! store ::dps/force-persist)
                  (await (async/wait-for #(= (count @commits) (count (get-sent-commits requests)))
                                         "all edits are still saved in commit order" {:signal requests$}))
                  (t/is (= (mapv (juxt :id :redo-changes) @commits)
                           (mapv (juxt :commit-id :changes) (get-sent-commits requests))))
                  (t/is (= before (subvec @commits 0 3))))
                (when overlap?
                  (ptk/emit! store dwu/undo)
                  (await (async/wait-for-store store #(= "Other" (other)) "only the independent edit is undone"))
                  (t/is (= [final 100] (mapv #(get-attr first-id %) [:content :width])))))))))))
    (finally (thw/teardown-wasm-mocks!))))

(t/deftest ^:async disjoint-auto-grow-sync-measurements-keep-their-own-origins
  (await (check-coalesced-auto-grow-sync false)))

(t/deftest ^:async overlapping-auto-grow-sync-measurements-drop-only-unsafe-history
  (await (check-coalesced-auto-grow-sync true)))

(defn- ^:async with-library-restore
  "Holds the restore RPC and captures saves at the Transit transport boundary."
  [scenario]
  (let [restore$   (rx/subject)
        posts      (atom [])
        errors     (atom [])
        send-save  (get-method rp/cmd! :default)
        prev-fetch (http/install-fetch-mock!
                    (fn [url opts]
                      (let [{:keys [id revn vern] :as body} (transit/decode-str (.-body ^js opts))]
                        (t/is (= (str "https://penpot.example.com/api/main/methods/update-file-v2?id=" id) url))
                        (t/is (= "POST" (.-method ^js opts)))
                        (swap! posts conj body)
                        (js/Promise.resolve (http/make-transit-response (thp/save-response revn vern))))))]
    (try
      (await
       (mock/with-mocks*
         {cf/public-uri (u/uri "https://penpot.example.com")}
         (await
          (with-library-persistence
            #(scenario (assoc % :restore$ restore$ :posts posts :errors errors))
            (fn [cmd params]
              (case cmd
                :update-file-v2 (send-save cmd params)
                :restore-file-snapshot (rx/take 1 restore$)
                (rx/of nil)))
            #(swap! errors conj %)))))
      (finally
        (rx/end! restore$)
        (http/restore-fetch! prev-fetch)))))

(defn- check-independent-rename-history
  [store other rename-row copy-state]
  (ptk/emit! store dwu/undo)
  (t/is (= "Other" (other)))
  (t/is (= ["Replacement" 100] (copy-state)) "undo leaves the mixed text and geometry in place")
  (ptk/emit! store dwu/redo)
  (t/is (= "Independent" (other)))
  (ptk/emit! store (dwu/undo-to-index -1))
  (t/is (= "Other" (other)))
  (ptk/emit! store (dwu/undo-to-index 0 rename-row))
  (t/is (= "Independent" (other)))
  (t/is (= ["Replacement" 100] (copy-state)) "History changes only the independent rename"))

(defn- ^:async check-replacement-restore-drain
  [{:keys [store file-id commits requests requests$ restore$ posts errors]}
   {:keys [order disjoint]} {:keys [page-id copy-id edited-id other-id group-a revision-a text width
                                    other font-ready sync-wait debounce$ sync-font$ edit-font$ measured]}]
  (let [snapshot    (uuid/next)
        context     (dch/get-commit-context @store file-id)
        before      @commits
        history     (get-history store)
        rename-row  (get-in history [:items 1 :history-id])
        group-b     (:undo-group (peek before))
        page-change (= :page-change order)
        restore-rpc #(some (fn [[cmd params]]
                             (when (= :restore-file-snapshot cmd) params))
                           @requests)]
    (t/is (= 3 (count before)))
    (t/is (= 3 (count (:items history))))
    (t/is (not= group-a group-b))
    (ptk/emit! store (versions/enter-restore snapshot))
    (ptk/emit! store (versions/confirm-restore (:token (versions/get-version-controls @store))))
    (t/is (= :draining (:phase (dch/get-active-restore @store))))
    (t/is (= context (dch/get-commit-context @store file-id)) "confirmation keeps the live base")
    (t/is (wrf/pending?) "pending text blocks the restore")
    (ptk/emit! store (dwpg/rename-page other-id "Blocked during restore") dwu/undo)
    (t/is (= history (get-history store)) "the drain does not admit edits or move the undo cursor")
    (t/is (= "Independent" (other)))
    (t/is (= before @commits))
    (await (async/wait-for #(= 3 (count (get-sent-commits requests)))
                           "the drain sends the edits already admitted" {:signal requests$}))
    (await (async/wait-for-store store #(dps/terminal-status? (:persistence %)) "the first saves settle"))
    (t/is (nil? (restore-rpc)) "the restore still waits for measurement")

    (when (not= :sync-first order)
      (if (#{:handed-off :ready} order)
        (rx/push! debounce$ :filter-batch)
        (rx/push! edit-font$ :cancel))
      ;; Keep A pending for another font check after B has lost admission.
      (let [checks @sync-wait]
        (rx/push! sync-font$ :still-loading)
        (t/is (> @sync-wait checks) "A keeps waiting after B loses admission"))
      (t/is (= before @commits) "B cannot publish geometry during the drain")
      (t/is (= 50 (width copy-id))))
    (when page-change
      (ptk/emit! store (dwpg/finalize-page file-id page-id))
      (t/is (nil? (:current-page-id @store))))
    (reset! font-ready true)
    (rx/push! sync-font$ :ready)
    (when-not page-change
      (await (async/wait-for-store store #(= 100 (width copy-id)) "the admitted resize lands")))
    (when (= :sync-first order)
      (await (async/wait-for-store store #(dps/terminal-status? (:persistence %)) "A's resize is saved"))
      (t/is (nil? (restore-rpc)) "B still has to release its task")
      (rx/push! edit-font$ :cancel))
    (rx/push! debounce$ :flush)
    (await (async/wait-for #(not (wrf/pending?)) "all reflow tasks close" {:signal (wrf/pending-s)}))
    (await (async/wait-for restore-rpc "the restore starts after the geometry saves" {:signal requests$}))
    (t/is (= {:file-id file-id :id snapshot} (restore-rpc)))
    (t/is (dps/terminal-status? (:persistence @store)) "the restore RPC sees the acknowledged saves")
    (t/is (= (if page-change 3 4) (count @commits)) "only live A can publish geometry during the drain")
    (t/is (= (if page-change 0 1) (thw/call-count :get-text-dimensions)) "only live A measures")
    (t/is (= (if page-change [] [[copy-id (if disjoint "From library" "Replacement")]])
             @measured) "A measures the live text, including B's accepted replacement")
    (t/is (= before (subvec @commits 0 3)) "the original accepted commits are untouched")
    (let [sent   (into [] (mapcat :commits) @posts)
          groups [revision-a (:undo-group (second before)) group-b]]
      (t/is (= (mapv (juxt :id :redo-changes) @commits)
               (mapv (juxt :commit-id :changes) sent)) "the POSTs preserve commit identity, redo and order")
      (if page-change
        (do
          (t/is (= 50 (width copy-id)) "a stale measurement cannot resize the old page")
          (t/is (= history (get-history store)))
          (t/is (= groups (mapv :undo-group sent))))
        (let [resize         (peek @commits)
              expected-group (when disjoint revision-a)]
          (t/is (= #{:derived/text-resize} (:revision-tags resize)))
          (t/is (= {:revision-undo-group expected-group} (select-keys resize [:revision-undo-group])))
          (t/is (= (conj groups expected-group) (mapv :undo-group sent)))
          (t/is (= {:undo-group expected-group} (select-keys (peek sent) [:undo-group])))
          (if disjoint
            (do
              (t/is (= group-a (:undo-group resize)))
              (t/is (= 50 (width edited-id)) "the blocked request on another shape does not resize")
              (t/is (= (mapv :history-id (:items history)) (mapv :history-id (:items (get-history store))))))
            (do
              (t/is (uuid? (:undo-group resize)))
              (t/is (not (contains? #{group-a group-b} (:undo-group resize))))
              (t/is (= [(second (:items history))] (:items (get-history store)))
                    "only the unsafe actions leave history"))))))
    (let [cause (ex-info "Restore connection failed" {:type :network})]
      (rx/error! restore$ cause)
      (await (async/wait-for-store store #(nil? (dch/get-active-restore %)) "the failed restore unlocks editing"))
      (t/is (= [cause] @errors))
      (t/is (= [:restore-file-snapshot]
               (into [] (comp (map first) (filter #{:restore-file-snapshot :get-file})) @requests)))
      (when-not (or disjoint page-change)
        (check-independent-rename-history store other rename-row
                                          #(vector (text copy-id) (width copy-id)))))))

(defn- ^:async check-replacement-during-sync-font-wait
  [{:keys [replacement-first disjoint replacement-before-registration restore-order with-persistence]
    :or {with-persistence with-library-persistence}}]
  (thw/setup-wasm-mocks!)
  (try
    (await
     (with-persistence
       (^:async fn [{:keys [store file-id commits requests requests$] :as fixture}]
         (let [old         (txt/change-text nil "Short")
               synced      (txt/change-text old "From library")
               library     (-> (cthf/sample-file :text-library)
                               (ctho/add-simple-component :component :main :main-text
                                                          :child-params {:type :text :grow-type :auto-width
                                                                         :width 50 :height 20 :content old}))
               file        (-> (cthf/sample-file nil :id file-id :page-label :design)
                               (cthc/instantiate-component :component :copy :library library
                                                           :children-labels [:copy-text])
                               (cths/add-sample-shape :separate :type :text :grow-type :auto-width
                                                      :width 50 :height 20 :content synced)
                               (cthf/add-sample-page :other :name "Other"))
               library     (cths/update-shape library :main-text :content synced)
               lib-id      (:id library)
               page-id     (cthi/id :design)
               other-id    (cthi/id :other)
               copy-id     (cthi/id :copy-text)
               edited-id   (if disjoint (cthi/id :separate) copy-id)
               group-a     (uuid/next)
               revision-a  (uuid/next)
               font-ready  (atom false)
               sync-wait   (atom 0)
               edit-wait   (atom false)
               measured    (atom [])
               debounce$   (rx/subject)
               register$   (rx/subject)
               sync-font$  (rx/subject)
               edit-font$  (rx/subject)
               confirm$    (rx/subject)
               debounce    rx/debounce
               delay       rx/delay
               timer       rx/timer
               resize-all  dwwt/resize-wasm-text-all
               shape-attr  (partial thp/shape-attr store file-id page-id)
               text        #(txt/content->text (shape-attr % :content))
               width       #(shape-attr % :width)
               other       #(:name (dsh/lookup-page @store file-id other-id))]
           (await
            (mock/with-mocks*
              {rx/debounce (mock/stub (fn [ms events]
                                        (if (= ms dwwt/debounce-resize-text-time)
                                          (rx/buffer-until debounce$ events)
                                          (debounce ms events))))
               dwwt/resize-wasm-text-all
               (fn
                 ([ids] (resize-all ids))
                 ([ids opts]
                  (let [resize (resize-all ids opts)]
                    (if (and replacement-before-registration (::dch/undo-origin opts))
                      (ptk/reify ::held-sync-resize
                        ptk/WatchEvent
                        (watch [_ _ _]
                          (rx/map (constantly resize) (rx/take 1 register$))))
                      resize))))
               rx/delay    (mock/stub (fn [ms events]
                                        (if (= ms 20)
                                          (rx/defer #(do (reset! edit-wait true)
                                                         (rx/concat (rx/ignore (rx/take 1 edit-font$)) events)))
                                          (delay ms events))))
               rx/timer    (mock/stub (fn [& args]
                                        (case (vec args)
                                          [20] (rx/defer #(do (swap! sync-wait inc) (rx/take 1 sync-font$)))
                                          [3000] (rx/take 1 confirm$)
                                          (apply timer args))))
               wasm.api/set-shape-text-content (mock/stub (fn [id content]
                                                            (swap! measured conj [id (txt/content->text content)])
                                                            nil))
               wasm.fonts/get-content-fonts (mock/stub (constantly [{:font-id "sourcesanspro"}]))
               wasm.fonts/font-ready?       (mock/stub (fn [_] @font-ready))}
              (try
                (ptk/emit! store
                           (thp/open-file-with-library file-id lib-id page-id (:data file) (:data library))
                           #(-> %
                                (assoc :workspace-load-id (uuid/next))
                                (update :features (fnil conj #{}) "render-wasm/v1")
                                (update-in [:files lib-id] assoc :library-of file-id :synced-at synced-at))
                           (dwl/sync-file file-id lib-id :components (cthi/id :component) group-a
                                          {:revision-undo-group revision-a}))
                (await (async/wait-for-store store #(= "From library" (text copy-id)) "sync installs its content"))
                (when-not replacement-before-registration
                  (rx/push! debounce$ :sync)
                  (t/is (= 1 @sync-wait) "the sync resize waits for fonts in the batch"))
                (when (= :ready restore-order)
                  (reset! font-ready true))
                (ptk/emit! store (dwpg/rename-page other-id "Independent")
                           (dwtx/replace-text-in-shapes [edited-id] "From library" "Replacement"))
                (await (async/wait-for-store store #(= "Replacement" (text edited-id))
                                             "the replacement installs without waiting for measurement"))
                (if (= :ready restore-order)
                  (do
                    (t/is (false? @edit-wait) "the replacement enters the batch without a font wait")
                    (reset! font-ready false))
                  (t/is (true? @edit-wait) "the replacement waits outside the batch"))
                (t/is (= 50 (width copy-id)))
                (when replacement-before-registration
                  (t/is (zero? @sync-wait))
                  (rx/push! register$ :sync)
                  (rx/push! debounce$ :sync)
                  (t/is (= 1 @sync-wait) "the owned resize starts while the replacement is already waiting"))
                (when (= :handed-off restore-order)
                  (let [handed-off (atom false)
                        sub        (->> (ptk/input-stream store)
                                        (rx/filter (ptk/type? ::dwwt/resize-wasm-text-debounce-inner))
                                        (rx/take 1)
                                        (rx/subs! #(reset! handed-off true)))]
                    (try
                      (reset! font-ready true)
                      (rx/push! edit-font$ :ready)
                      (t/is @handed-off "the replacement enters the batch before confirmation")
                      (finally
                        (reset! font-ready false)
                        (rx/dispose! sub)))))
                (if restore-order
                  (await
                   (check-replacement-restore-drain
                    fixture {:order restore-order :disjoint disjoint}
                    {:page-id page-id :copy-id copy-id :edited-id edited-id :other-id other-id :group-a group-a
                     :revision-a revision-a :text text :width width :other other :font-ready font-ready
                     :sync-wait sync-wait :debounce$ debounce$ :sync-font$ sync-font$ :edit-font$ edit-font$
                     :measured measured}))
                  (let [before      @commits
                        rename-row  (:history-id (second (:items (get-history store))))
                        group-b     (:undo-group (peek before))]
                    (t/is (= 3 (count before)))
                    (t/is (not= group-a group-b))
                    (reset! font-ready true)
                    (if replacement-first
                      (do (rx/push! edit-font$ :ready)
                          (rx/push! debounce$ :resize))
                      (rx/push! sync-font$ :ready))
                    (await (async/wait-for-store store #(= 100 (width copy-id)) "the first effective resize lands"))
                    (let [resize (peek @commits)]
                      (t/is (= 4 (count @commits)) "the copy's geometry is committed once")
                      (t/is (= #{:derived/text-resize} (:revision-tags resize)))
                      (t/is (= {:revision-undo-group (when disjoint revision-a)}
                               (select-keys resize [:revision-undo-group])))
                      (if disjoint
                        (t/is (= group-a (:undo-group resize)))
                        (do
                          (t/is (not (contains? #{group-a group-b} (:undo-group resize))))
                          (t/is (= [rename-row] (mapv :history-id (:items (get-history store)))))))
                      (ptk/emit! store ::dps/force-persist)
                      (await (async/wait-for #(= 4 (count (get-sent-commits requests)))
                                             "update-file-v2 retains the edits and the resize" {:signal requests$}))
                      (let [sent (get-sent-commits requests)]
                        (t/is (= (mapv (fn [commit] [(:id commit) (get commit :revision-undo-group (:undo-group commit))
                                                     (:redo-changes commit)])
                                       (conj before resize))
                                 (mapv (juxt :commit-id :undo-group :changes) sent)))
                        (t/is (= {:undo-group (when disjoint revision-a)}
                                 (select-keys (peek sent) [:undo-group]))))
                      (t/is (= before (subvec @commits 0 3)))
                      (when-not replacement-first
                        (rx/push! edit-font$ :ready)
                        (rx/push! debounce$ :resize))
                      (await (async/->promise (wrf/settled [copy-id edited-id])))
                      (if disjoint
                        (do
                          (t/is (= 5 (count @commits)))
                          (t/is (= group-b (:undo-group (peek @commits))) "the separate request keeps its legacy group"))
                        (do
                          (t/is (= 4 (count @commits)) "the second timer cannot write the same size again")
                          (check-independent-rename-history store other rename-row
                                                            #(vector (text copy-id) (width copy-id))))))))
                (finally
                  (ptk/emit! store (ptk/data-event ::dw/finalize-workspace))
                  (run! rx/end! [debounce$ register$ sync-font$ edit-font$ confirm$])))))))))
    (finally (thw/teardown-wasm-mocks!))))

(t/deftest ^:async a-sync-font-retry-sees-an-unowned-replacement-waiting-outside-the-batch
  (await (check-replacement-during-sync-font-wait {})))

(t/deftest ^:async an-unowned-replacement-that-enters-the-batch-first-is-still-mixed
  (await (check-replacement-during-sync-font-wait {:replacement-first true})))

(t/deftest ^:async a-sync-resize-sees-a-replacement-already-waiting-when-it-registers
  (await (check-replacement-during-sync-font-wait {:replacement-before-registration true})))

(t/deftest ^:async a-font-wait-on-another-text-does-not-obscure-a-sync-origin
  (await (check-replacement-during-sync-font-wait {:disjoint true})))

(defn- check-replacement-during-restore
  [order & [opts]]
  (check-replacement-during-sync-font-wait (assoc opts :restore-order order :with-persistence with-library-restore)))

(t/deftest ^:async a-replacement-denied-before-sync-measures-still-mixes-the-restore-drain-origin
  (await (check-replacement-during-restore :replacement-first)))

(t/deftest ^:async a-replacement-still-awaiting-fonts-when-sync-measures-mixes-the-restore-drain-origin
  (await (check-replacement-during-restore :sync-first)))

(t/deftest ^:async a-replacement-denied-after-handoff-still-mixes-the-restore-drain-origin
  (await (check-replacement-during-restore :handed-off)))

(t/deftest ^:async an-initially-ready-replacement-in-the-batch-keeps-its-cause-during-restore
  (await (check-replacement-during-restore :ready)))

(t/deftest ^:async a-replacement-denied-on-another-shape-keeps-the-sync-origin-during-restore
  (await (check-replacement-during-restore :replacement-first {:disjoint true})))

(t/deftest ^:async leaving-the-page-during-a-restore-drain-cancels-mixed-text-measurement
  (await (check-replacement-during-restore :page-change)))

(t/deftest ^:async a-component-edit-drains-its-touch-sync-resize-and-layout-before-restore
  (thw/setup-wasm-mocks!)
  (try
    (await
     (with-library-persistence
       (^:async fn [{:keys [store file-id commits]}]
         (let [old-content (txt/change-text nil "Short")
               new-content (txt/change-text old-content "Edited main text")
               file        (-> (cthf/sample-file nil :id file-id)
                               (ctho/add-frame :main-board
                                               (assoc cls/initial-flex-layout
                                                      :layout-padding {:p1 0 :p2 12 :p3 0 :p4 12}))
                               (cths/add-sample-shape :main-text :type :text :parent-label :main-board
                                                      :grow-type :auto-width :width 50 :height 20
                                                      :content old-content)
                               (cthc/make-component :text-component :main-board)
                               (cthc/instantiate-component :text-component :copy-board
                                                           {:children-labels [:copy-text]}))
               page-id     (cthf/current-page-id file)
               main-id     (cthi/id :main-text)
               copy-id     (cthi/id :copy-text)
               board-id    (cthi/id :copy-board)
               layout$     (rx/subject)
               propagate   wasm.api/propagate-modifiers
               buffer-time rx/buffer-time
               get-attr    (partial thp/shape-attr store file-id page-id copy-id)
               tags        [:derived/touch-component :derived/component-sync
                            :derived/text-resize :derived/reflow]]
           (await
            (mock/with-mocks*
              {dwt.wasm/render-thumbnail (mock/stub (fn [& _] nil))
               wasm.api/propagate-modifiers
               (fn [entries snap-pixel? snap-ignore-axis]
                 (if (some #(= board-id (first %)) entries)
                   [[copy-id (gmt/translate-matrix (gpt/point 12 0))]]
                   (propagate entries snap-pixel? snap-ignore-axis)))
               rx/buffer-time
               (mock/stub (fn [ms events]
                            (if (= 100 ms)
                              (rx/buffer-until layout$ events)
                              (buffer-time ms events))))}
              (try
                (ptk/emit! store
                           (thp/open-file file-id page-id (:data file))
                           #(-> %
                                (assoc :workspace-load-id (uuid/next))
                                (update :features (fnil conj #{}) "render-wasm/v1"))
                           (dwsl/initialize-shape-layout)
                           (dwl/watch-component-changes))
                (let [original-x (get-attr :x)
                      redo       (thp/set-attr page-id main-id :content new-content)
                      undo       (thp/set-attr page-id main-id :content old-content)]
                  (ptk/emit! store
                             (dch/commit-changes {:redo-changes [redo] :undo-changes [undo]})
                             ;; Hold the real edit gate in the drain phase, before
                             ;; the component watcher inspects the accepted edit.
                             #(assoc-in % [:workspace-versions :restore]
                                        {:phase :draining
                                         :opening (select-keys % [:current-file-id :workspace-load-id])}))
                  (t/is (dch/restore-edit-blocked? @store file-id))
                  (await (async/wait-for-store store #(= 100 (get-attr :width))
                                               "the synced copy resizes during the drain"))
                  (t/is (= new-content (get-attr :content)))
                  (rx/push! layout$ :flush)
                  (await (async/wait-for-store store #(= (+ original-x 12) (get-attr :x))
                                               "layout moves the synced copy during the drain"))
                  (t/is (= (into [#{}] (map hash-set) tags) (mapv :revision-tags @commits)))
                  (t/is (= (repeat 5 file-id) (map :file-id @commits))))
                (finally
                  (ptk/emit! store (dwsl/finalize-shape-layout))))))))))
    (finally
      (thw/teardown-wasm-mocks!))))

(t/deftest ^:async auto-grow-sync-keeps-unknown-provenance-through-reflow
  (await (check-auto-grow-sync nil :layout)))

(defn- ^:async check-remeasure-only-layout
  [provenance]
  (let [file-id     (uuid/next)
        page-id     (uuid/next)
        text-id     (uuid/next)
        local-group (uuid/next)
        content     (txt/change-text nil "Short")
        text        (cts/setup-shape {:id text-id :type :text :grow-type :auto-width :content content})
        change      (thp/set-attr page-id text-id :content (txt/change-text content "New library text"))
        context     {:file-id file-id :vern 0}
        commit      (merge {:file-id file-id :redo-changes [change] :undo-group local-group
                            ::dch/context context}
                           provenance)
        events      (#'dwl/sync-file-follow-up commit [] page-id {text-id text} true)
        layouts     (await (async/->promise
                            (->> events
                                 (rx/filter (ptk/type? :layout/update))
                                 (rx/map deref)
                                 (rx/reduce conj []))))]
    (t/is (= [(merge {:file-id file-id :page-id page-id :ids [text-id] :undo-group local-group
                      ::dch/derived-from context
                      ::dch/undo-origin local-group}
                     provenance)]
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
  (filterv #(= ::dwl/touch-components (:origin %)) @commits))

(t/deftest ^:async a-standalone-touch-does-not-claim-the-last-undo-group
  (await
   (with-local-components
     (^:async fn [{:keys [store page-id commits] :as fixture}]
       (let [group (uuid/next)]
         (ptk/emit! store (change-opacity page-id :main-child 1 0.5 {:undo-group group})
                    (dwl/touch-components [(cthi/id :component)]))
         (let [[source touch] (await (flush-commits fixture 2))
               [local] (get-touch-commits commits)]
           (t/is (= [group nil] (mapv :undo-group [source touch])))
           (t/is (= [:derived/touch-component] (:tags touch)))
           (t/is (= [group] (mapv :undo-group (get-in @store [:workspace-undo :items]))))
           (t/is (not= group (:undo-group local)))))))))

(t/deftest ^:async components-changed-touch-keeps-provenance-out-of-local-rollback
  (await
   (with-local-components
     (^:async fn [{:keys [store file-id page-id commits] :as fixture}]
       (let [group (uuid/next)]
         (ptk/emit! store (change-opacity page-id :main-child 1 0.5 {:undo-group group})
                    (dwl/components-changed #{(cthi/id :component)} file-id group))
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

(defn- ^:async check-sync-without-status-update
  [disconnect?]
  (await
   (with-external-library
     (^:async fn [{:keys [store file-id page-id lib-id lib-page requests requests$]}]
       (let [timer$         (rx/subject)
             timer-started? (atom false)
             wait-called?   (atom false)
             persisted?     (atom false)
             timer          rx/timer
             wait-persisted dps/wait-persisted
             wait-stream    (fn
                              ([] (reset! wait-called? true)
                                  (rx/tap #(reset! persisted? true) (wait-persisted)))
                              ([ms] (reset! wait-called? true)
                                    (rx/tap #(reset! persisted? true) (wait-persisted ms))))]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub
                       (fn [& args]
                         (if (= [3000] (vec args))
                           (rx/defer #(do (reset! timer-started? true)
                                          (rx/take 1 timer$)))
                           (apply timer args))))
             dps/wait-persisted wait-stream}
            (ptk/emit! store
                       (change-opacity lib-page :main-child 1 0.5 {:file-id lib-id})
                       (if disconnect? identity #(assoc-in % [:files lib-id :deleted-at] (js/Date. 5000)))
                       (dwl/sync-file file-id lib-id))
            (await (async/wait-for-store
                    store
                    #(= 0.5 (thp/shape-attr store file-id page-id (cthi/id :copy-child) :opacity))
                    "the consumer copy receives the library change"))
            (ptk/emit! store ::dps/force-persist)
            (await (async/wait-for
                    #(some (fn [[cmd params]]
                             (and (= :update-file-v2 cmd)
                                  (= file-id (:id params))))
                           @requests)
                    "the consumer save is sent" {:signal requests$}))
            (await (async/wait-for (fn [] @timer-started?) "the sync save timer starts"))
            (when disconnect?
              (ptk/emit! store #(update % :files dissoc lib-id)))
            (rx/push! timer$ :timer)
            (await (async/wait-for (fn [] @wait-called?) "the sync waits for persistence"))
            (await (async/wait-for (fn [] @persisted?) "the sync save is persisted"))
            (await (async/settle))
            (let [sent    (filter #(= file-id (:file-id %)) (get-sent-commits requests))
                  changes (mapcat :changes sent)]
              (t/is (seq sent))
              (t/is (some (fn [change]
                            (and (= :mod-obj (:type change))
                                 (= (cthi/id :copy-child) (:id change))
                                 (some #(and (= :opacity (:attr %)) (= 0.5 (:val %)))
                                       (:operations change))))
                          changes)))
            (t/is (not-any? #(= :update-file-library-sync-status (first %)) @requests))
            (t/is (dps/terminal-status? (:persistence @store)))
            (t/is (not= synced-at (get-in @store [:files lib-id :synced-at])))))
         (await (async/settle))
         (t/is (not-any? #(= :update-file-library-sync-status (first %)) @requests)))))))

(t/deftest ^:async a-marked-library-sync-saves-the-consumer-without-marking-the-library
  (await (check-sync-without-status-update false)))

(t/deftest ^:async a-library-disconnected-during-save-does-not-receive-a-sync-date
  (await (check-sync-without-status-update true)))

(t/deftest ^:async an-active-library-sync-marks-it-only-after-confirmation
  (let [ack$            (rx/subject)
        ack-subscribed? (atom false)
        timer$          (rx/subject)
        timer-started?  (atom false)
        wait-called?    (atom false)
        persisted?      (atom false)
        timer           rx/timer
        wait-persisted  dps/wait-persisted
        wait-stream     (fn
                          ([] (reset! wait-called? true)
                              (rx/tap #(reset! persisted? true) (wait-persisted)))
                          ([ms] (reset! wait-called? true)
                                (rx/tap #(reset! persisted? true) (wait-persisted ms))))]
    (await
     (with-external-library
       (^:async fn [{:keys [store file-id page-id lib-id lib-page requests requests$]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub
                       (fn [& args]
                         (if (= [3000] (vec args))
                           (rx/defer #(do (reset! timer-started? true)
                                          (rx/take 1 timer$)))
                           (apply timer args))))
             dps/wait-persisted wait-stream}
            (ptk/emit! store
                       (change-opacity lib-page :main-child 1 0.5 {:file-id lib-id})
                       (dwl/sync-file file-id lib-id))
            (await (async/wait-for-store
                    store
                    #(= 0.5 (thp/shape-attr store file-id page-id (cthi/id :copy-child) :opacity))
                    "the consumer copy receives the library change"))
            (ptk/emit! store ::dps/force-persist)
            (await (async/wait-for
                    #(some (fn [[cmd params]]
                             (and (= :update-file-v2 cmd)
                                  (= file-id (:id params))))
                           @requests)
                    "the consumer save is sent" {:signal requests$}))
            (await (async/wait-for (fn [] @timer-started?) "the sync save timer starts"))
            (rx/push! timer$ :timer)
            (await (async/wait-for (fn [] @wait-called?) "the sync waits for persistence"))
            (await (async/wait-for (fn [] @ack-subscribed?) "the save response is subscribed"))
            (await (async/settle))
            (t/is (not @persisted?))
            (t/is (not-any? #(= :update-file-library-sync-status (first %)) @requests))
            (let [[_ {:keys [revn vern]}] (first (filter (fn [[cmd params]]
                                                           (and (= :update-file-v2 cmd)
                                                                (= file-id (:id params))))
                                                         @requests))]
              (rx/push! ack$ (thp/save-response revn vern)))
            (await (async/wait-for
                    #(some (fn [[cmd _]] (= :update-file-library-sync-status cmd)) @requests)
                    "the confirmed save marks the library as synced"
                    {:signal requests$}))
            (await (async/settle))
            (t/is (= [[:update-file-library-sync-status {:file-id file-id :library-id lib-id}]]
                     (filterv #(= :update-file-library-sync-status (first %)) @requests)))
            (t/is (true? @persisted?)))))
       (fn [params]
         (if (= (cthi/id :library) (:id params))
           (rx/of (thp/save-response (:revn params) (:vern params)))
           (rx/defer #(do (reset! ack-subscribed? true) ack$))))))))

(t/deftest ^:async a-rejected-save-on-a-marked-library-waits-for-the-live-rollback-to-check-the-notice
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        undo-group (uuid/next)
        store      (library-store file-id library-id)
        calls      (atom [])
        targets    {:file-ids #{file-id} :undo-groups #{undo-group}}]
    (ptk/emit! store #(assoc-in % [:files library-id :deleted-at] (js/Date. 5000)))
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
       (t/is (empty? @calls))
       (t/is (nil? (::notices @store)))

       (ptk/emit! store
                  (ptk/data-event ::dps/rolled-back (assoc targets :undo-groups #{(uuid/next)}))
                  (ptk/data-event ::dps/rolled-back (assoc targets :file-ids #{(uuid/next)})))
       (await (async/settle))
       (t/is (nil? (::notices @store)))

       (ptk/emit! store
                  #(update % :workspace-global dissoc :preview-id)
                  (ptk/data-event ::dps/rolled-back targets))
       (await (async/wait-for-store store #(= 1 (::notices @store))
                                    "the live rollback checks the notice"))
       (t/is (= (js/Date. 5000) (get-in @store [:files library-id :deleted-at])))
       (ptk/emit! store (ptk/data-event ::dps/rolled-back targets))
       (await (async/settle))
       (t/is (= 1 (::notices @store)))
       (t/is (empty? @calls))))))

(t/deftest ^:async a-saved-sync-of-a-marked-library-clears-the-same-restore-invalidation
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        store      (library-store file-id library-id)
        first-at   (js/Date. 5000)
        saved      (rx/subject)
        wait-started? (atom false)
        calls      (atom [])
        wait-stream (fn
                      ([] (rx/defer #(do (reset! wait-started? true) (rx/take 1 saved))))
                      ([_] (rx/defer #(do (reset! wait-started? true) (rx/take 1 saved)))))]
    (ptk/emit! store #(-> %
                          (assoc-in [:files library-id :deleted-at] (js/Date. 4000))
                          (assoc-in [:files library-id ::dps/restored-library-at] first-at)))
    (await
     (mock/with-mocks*
       {rx/timer           (mock/stub (fn [& _] (rx/of 0)))
        dps/wait-persisted wait-stream
        rp/cmd!            (mock/stub (fn [cmd _]
                                        (swap! calls conj cmd)
                                        (rx/of nil)))}
       (ptk/emit! store (dwl/sync-file file-id library-id))
       (await (async/wait-for #(not= synced-at (get-in @store [:files library-id :synced-at]))
                              "the sync date advances locally"))
       (await (async/wait-for (fn [] @wait-started?) "the sync waits for persistence"))
       (rx/push! saved :saved)
       (await (async/settle))
       (t/is (nil? (get-in @store [:files library-id ::dps/restored-library-at])))
       (t/is (not-any? #(= :update-file-library-sync-status %) @calls))))))

(t/deftest ^:async a-saved-sync-of-a-marked-library-keeps-a-later-restore-invalidation
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        store      (library-store file-id library-id)
        first-at   (js/Date. 5000)
        later-at   (js/Date. 6000)
        saved      (rx/subject)
        wait-started? (atom false)
        calls      (atom [])
        wait-stream (fn
                      ([] (rx/defer #(do (reset! wait-started? true) (rx/take 1 saved))))
                      ([_] (rx/defer #(do (reset! wait-started? true) (rx/take 1 saved)))))]
    (ptk/emit! store #(-> %
                          (assoc-in [:files library-id :deleted-at] (js/Date. 4000))
                          (assoc-in [:files library-id ::dps/restored-library-at] first-at)))
    (await
     (mock/with-mocks*
       {rx/timer           (mock/stub (fn [& _] (rx/of 0)))
        dps/wait-persisted wait-stream
        rp/cmd!            (mock/stub (fn [cmd _]
                                        (swap! calls conj cmd)
                                        (rx/of nil)))}
       (ptk/emit! store (dwl/sync-file file-id library-id))
       (await (async/wait-for #(not= synced-at (get-in @store [:files library-id :synced-at]))
                              "the sync date advances locally"))
       (await (async/wait-for (fn [] @wait-started?) "the sync waits for persistence"))
       (ptk/emit! store #(assoc-in % [:files library-id ::dps/restored-library-at] later-at))
       (rx/push! saved :saved)
       (await (async/settle))
       (t/is (= later-at (get-in @store [:files library-id ::dps/restored-library-at])))
       (t/is (not-any? #(= :update-file-library-sync-status %) @calls))))))
