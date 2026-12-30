;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-position-data-test
  "Position data for texts edited in local commits, left unset while a page
   is still loading into WASM."
  (:require
   [app.common.render-wasm.wasm :as wasm-state]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dcmt]
   [app.main.data.fonts :as df]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.texts :as dwt]
   [app.main.data.workspace.versions :as dwv]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.render-wasm :as wasm]
   [app.render-wasm.api :as wasm.api]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [frontend-tests.helpers.state :as ths]
   [okulary.core :as l]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(def ^:private text-id (random-uuid))
(def ^:private rect-id (random-uuid))
(def ^:private deleted-text-id (random-uuid))

(def ^:private objects
  {text-id         {:id text-id :type :text}
   rect-id         {:id rect-id :type :rect}
   deleted-text-id {:id deleted-text-id :type :text}})

(def ^:private commits
  [{:redo-changes [{:type :mod-obj :id text-id}
                   {:type :mod-obj :id rect-id}
                   {:type :del-obj :id deleted-text-id}]}])

(def ^:private position-data
  [{:x 0 :y 0 :width 80 :height 16 :fills [] :text "hello"}])

(defn- get-with-loading
  "Runs `get-text-position-data` with the WASM loading flag set to `loading`,
  counting calls to `calculate-position-data`."
  [loading]
  (let [calls (atom 0)]
    (reset! wasm.api/shapes-loading? loading)
    (try
      (with-redefs [wasm.api/calculate-position-data
                    (fn [_shape]
                      (swap! calls inc)
                      position-data)]
        {:result (vec (dw/get-text-position-data commits objects))
         :calls  @calls})
      (finally
        (reset! wasm.api/shapes-loading? false)))))

(t/deftest computes-position-data-for-edited-texts
  (let [{:keys [result calls]} (get-with-loading false)]
    (t/is (= [[text-id position-data]] result))
    (t/is (= 1 calls))))

(t/deftest leaves-position-data-unset-while-shapes-load
  (let [{:keys [result calls]} (get-with-loading true)]
    (t/is (= [[text-id nil]] result))
    (t/is (zero? calls))))

(t/deftest ^:async schedule-page-position-data-waits-for-wasm-paint
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :wasm})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        events  (atom [])
        stream  (rx/subject)
        watch   (ptk/watch (dw/schedule-page-position-data file-id page-id)
                           @store
                           stream)
        done    (async/observe watch
                               :on-next #(swap! events conj %)
                               :timeout-ms 2000)]
    (await (async/settle))
    (rx/push! stream (ptk/data-event ::wasm.api/page-painted (random-uuid)))
    (await (async/settle))
    (t/is (empty? @events)
          "must not fill position-data before this page paints")
    (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
    (await done)
    (t/is (= [::dw/update-page-position-data]
             (mapv ptk/type @events)))))

(t/deftest ^:async schedule-page-position-data-misses-paint-emitted-first
  ;; Vern reload must subscribe the schedule watch before emit-page-painted:
  ;; the store stream is hot, so a paint that already fired is not replayed.
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :wasm})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        events  (atom [])
        stream  (rx/subject)]
    (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
    (let [sub (->> (ptk/watch (dw/schedule-page-position-data file-id page-id)
                              @store
                              stream)
                   (rx/subs! #(swap! events conj %)))]
      (try
        (await (async/settle))
        (t/is (empty? @events)
              "a paint emitted before the watch must not start the fill")
        (finally
          (rx/dispose! sub))))))

(t/deftest ^:async schedule-page-position-data-runs-immediately-without-wasm
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :svg})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        events  (atom [])]
    (await (async/observe
            (ptk/watch (dw/schedule-page-position-data file-id page-id)
                       @store
                       (rx/empty))
            :on-next #(swap! events conj %)))
    (t/is (= [::dw/update-page-position-data]
             (mapv ptk/type @events)))))

(defn- file-with-texts-missing-position-data
  [n]
  (reduce
   (fn [file i]
     (ctho/add-text file (keyword (str "text" i)) (str "t" i)))
   (cthf/sample-file :file1 :page-label :page1)
   (range n)))

(t/deftest ^:async update-page-position-data-commits-in-chunks
  (let [;; One past the chunk size forces two commits with async yields.
        n        17
        file     (file-with-texts-missing-position-data n)
        store    (ths/setup-store file {:renderer :wasm})
        commits  (atom [])
        sub      (->> (ptk/input-stream store)
                      (rx/filter (ptk/type? :app.main.data.changes/commit-changes))
                      (rx/subs! #(swap! commits conj %)))]
    (await
     (mock/with-mocks*
       {wasm.api/calculate-position-data (mock/stub (fn [_] position-data))}
       (ptk/emit! store (dw/update-page-position-data))
       (await (async/wait-for #(= 2 (count @commits)) "two chunk commits"))))
    (rx/dispose! sub)
    (t/is (= 2 (count @commits)))))

(t/deftest ^:async schedule-page-position-data-stops-on-finalize-page
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :wasm})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        events  (atom [])
        stream  (rx/subject)
        sub     (->> (ptk/watch (dw/schedule-page-position-data file-id page-id)
                                @store
                                stream)
                     (rx/subs! #(swap! events conj %)))]
    (try
      (rx/push! stream (dwpg/finalize-page file-id page-id))
      (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
      (await (async/settle))
      (t/is (empty? @events)
            "a waiter stopped by finalize-page must ignore a later paint")
      (finally
        (rx/dispose! sub)))))

(t/deftest ^:async schedule-page-position-data-stops-on-finalize-workspace
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :wasm})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        team-id (random-uuid)
        events  (atom [])
        stream  (rx/subject)
        sub     (->> (ptk/watch (dw/schedule-page-position-data file-id page-id)
                                @store
                                stream)
                     (rx/subs! #(swap! events conj %)))]
    (try
      (rx/push! stream (dw/finalize-workspace team-id file-id))
      (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
      (await (async/settle))
      (t/is (empty? @events)
            "a waiter stopped by finalize-workspace must ignore a later paint")
      (finally
        (rx/dispose! sub)))))

(t/deftest ^:async schedule-page-position-data-stops-on-initialize-workspace
  (let [file    (cthf/sample-file :file1 :page-label :page1)
        store   (ths/setup-store file {:renderer :wasm})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        team-id (random-uuid)
        events  (atom [])
        stream  (rx/subject)
        sub     (->> (ptk/watch (dw/schedule-page-position-data file-id page-id)
                                @store
                                stream)
                     (rx/subs! #(swap! events conj %)))]
    (try
      (rx/push! stream (dw/initialize-workspace team-id file-id))
      (rx/push! stream (ptk/data-event ::wasm.api/page-painted page-id))
      (await (async/settle))
      (t/is (empty? @events)
            "a waiter stopped by a newer workspace init must ignore a later paint")
      (finally
        (rx/dispose! sub)))))

(t/deftest ^:async update-page-position-data-stops-after-page-finalize
  (let [n        17
        file     (file-with-texts-missing-position-data n)
        store    (ths/setup-store file {:renderer :wasm})
        file-id  (:id file)
        page-id  (cthf/current-page-id file)
        commits  (atom [])
        sub      (->> (ptk/input-stream store)
                      (rx/filter dch/commit?)
                      (rx/subs! #(swap! commits conj %)))]
    (await
     (mock/with-mocks*
       {wasm.api/calculate-position-data (mock/stub (fn [_] position-data))}
       (ptk/emit! store (dw/update-page-position-data file-id page-id))
       (await (async/wait-for-store store #(seq @commits) "first chunk commit"))
       (ptk/emit! store (dwpg/finalize-page file-id page-id))
       (await (async/settle))
       (t/is (= 1 (count @commits))
             "later chunks must not commit after leaving the page")))
    (rx/dispose! sub)))

(t/deftest ^:async update-page-position-data-keeps-newer-same-page-data
  (let [n         17
        file      (file-with-texts-missing-position-data n)
        store     (ths/setup-store file {:renderer :wasm})
        file-id   (:id file)
        page-id   (cthf/current-page-id file)
        commits   (atom [])
        calls     (atom 0)
        newer     [{:x 1 :y 2 :width 10 :height 8 :text "edited"}]
        sub       (->> (ptk/input-stream store)
                       (rx/filter dch/commit?)
                       (rx/subs! #(swap! commits conj %)))]
    (await
     (mock/with-mocks*
       {wasm.api/calculate-position-data
        (mock/stub (fn [_]
                     (swap! calls inc)
                     position-data))}
       (ptk/emit! store (dw/update-page-position-data file-id page-id))
       (await (async/wait-for-store store #(seq @commits) "first chunk commit"))
       (let [objects (dsh/lookup-page-objects @store file-id page-id)
             pending (->> (vals objects)
                          (filter #(and (= :text (:type %))
                                        (nil? (:position-data %))))
                          first)
             text-id (:id pending)]
         (t/is (some? text-id) "a later-chunk text is still missing data")
         (swap! store assoc-in
                [:files file-id :data :pages-index page-id :objects text-id :position-data]
                newer)
         (await (async/settle))
         (await (async/settle))
         (t/is (= 16 @calls)
               "the later chunk must not remeasure a text that already has data")
         (t/is (= 1 (count @commits))
               "the later chunk must skip a text that already has data")
         (t/is (= newer (:position-data
                         (get (dsh/lookup-page-objects @store file-id page-id)
                              text-id)))
               "a later chunk must not overwrite newer position-data"))))
    (rx/dispose! sub)))

(t/deftest ^:async a-chunk-cannot-measure-a-replaced-base-with-the-same-page-id
  (let [file    (file-with-texts-missing-position-data 1)
        store   (ths/setup-store file {:renderer :wasm})
        file-id (:id file)
        page-id (cthf/current-page-id file)
        state   @store
        chunks  (atom [])]
    (try
      (await (async/observe (ptk/watch (dw/update-page-position-data file-id page-id)
                                       state
                                       (rx/subject))
                            :on-next #(swap! chunks conj %)))
      (t/is (= 1 (count @chunks)))
      (when-let [chunk (first @chunks)]
        (await
         (mock/with-mocks*
           {wasm.api/calculate-position-data (fn [_] (t/is false "must not measure a replaced base"))}
           (let [commits (atom [])
                 newer   (assoc-in state [:files file-id :vern] (inc (:vern file 0)))]
             (await (async/observe (ptk/watch chunk newer (rx/empty))
                                   :on-next #(swap! commits conj %)))
             (t/is (empty? @commits))))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async update-page-position-data-commits-ignore-wasm
  (let [n        17
        file     (file-with-texts-missing-position-data n)
        store    (ths/setup-store file {:renderer :wasm})
        file-id  (:id file)
        commits  (atom [])
        sub      (->> (ptk/input-stream store)
                      (rx/filter (ptk/type? :app.main.data.changes/commit))
                      (rx/map deref)
                      (rx/filter #(contains? (:tags %) :position-data))
                      (rx/subs! #(swap! commits conj %)))]
    (await
     (mock/with-mocks*
       {wasm.api/calculate-position-data (mock/stub (fn [_] position-data))}
       (ptk/emit! store (dw/update-page-position-data))
       (await (async/wait-for #(= 2 (count @commits)) "two chunk commits"))))
    (rx/dispose! sub)
    (t/is (every? :ignore-wasm? @commits)
          "position-data commits must skip WASM shape sync")
    (t/is (every? #(= file-id (:file-id %)) @commits)
          "position-data commits must target the walked file")
    (t/is (every? #(= #{:derived/position-data} (:revision-tags %)) @commits))
    (t/is (every? #(and (contains? % :revision-undo-group) (nil? (:revision-undo-group %))) @commits)
          "page fill has no source action and must not claim its local undo group")))

(defn- sample-file
  []
  (-> (cthf/sample-file :file)
      (cths/add-sample-shape :first-text :type :text)
      (cths/add-sample-shape :second-text :type :text)
      (cths/add-sample-shape :rect :type :rect)))

(defn- listen-for-commits
  [store record]
  (->> (ptk/input-stream store)
       (rx/filter dch/commit?)
       (rx/map deref)
       (rx/subs! #(swap! record conj %))))

(t/deftest ^:async classic-position-data-records-a-known-cause
  (let [store   (ths/setup-store (sample-file) {:renderer :svg})
        group   (random-uuid)
        record  (atom [])
        sub     (listen-for-commits store record)
        id      (cthi/id :first-text)]
    (try
      (ptk/emit! store (dwt/update-position-data id position-data {:revision-undo-group group}))
      (await (async/wait-for-store store #(seq @record) "position-data commit"))
      (await (async/settle))
      (let [[commit] @record]
        (t/is (= 1 (count @record)))
        (t/is (= position-data (get-in (dsh/lookup-page-objects @store) [id :position-data])))
        (t/is (= #{:derived/position-data} (:revision-tags commit)))
        (t/is (= group (:revision-undo-group commit)))
        (t/is (not= group (:undo-group commit)))
        (t/is (true? (:stack-undo? commit))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async page-heal-records-position-data-without-a-causal-group
  (let [store  (ths/setup-store (sample-file))
        record (atom [])
        sub    (listen-for-commits store record)]
    (await
     (mock/with-mocks*
       {wasm.api/calculate-position-data (constantly position-data)}
       (try
         (ptk/emit! store (dw/update-page-position-data))
         (await (async/wait-for-store store #(seq @record) "page heal commit"))
         (await (async/settle))
         (let [[commit] @record]
           (t/is (= 1 (count @record)))
           (t/is (= 2 (count (:redo-changes commit))))
           (t/is (= #{:position-data} (:tags commit)))
           (t/is (= #{:derived/position-data} (:revision-tags commit)))
           (t/is (contains? commit :revision-undo-group))
           (t/is (nil? (:revision-undo-group commit)))
           (t/is (false? (:save-undo? commit))))
         (finally
           (rx/dispose! sub)
           (rx/dispose! store)))))))

(defn- rename
  [file-id page-id id group name]
  (dch/commit-changes
   {:file-id file-id
    :undo-group group
    :save-undo? false
    :redo-changes [{:type :mod-obj :page-id page-id :id id
                    :operations [{:type :set :attr :name :val name}]}]}))

(defn- with-position-data-watcher
  [store calculate-position-data scenario]
  (let [no-op (mock/stub (fn [& _] (ptk/data-event ::no-op nil)))]
    (mock/with-mocks*
      {wasm/module (atom (js/Promise.resolve false))
       wasm-state/ready? (constantly true)
       wasm.api/initialized? (constantly false)
       wasm.api/shapes-loading? (atom false)
       refs/workspace-page-objects (l/derived dsh/lookup-page-objects store)
       refs/current-page-id (l/derived :current-page-id store)
       dw/initialize-file no-op
       dcmt/retrieve-comment-threads no-op
       dcmt/fetch-profiles no-op
       df/fetch-fonts no-op
       mw/ask! (mock/stub (fn [_] (rx/empty)))
       wasm.api/calculate-position-data calculate-position-data}
      ;; This fixture stubs file loading; no bundle starts the edit watchers.
      (ptk/emit! store (dw/initialize-workspace (random-uuid) (:current-file-id @store))
                 (dw/initialize-edit-watchers))
      (scenario))))

(defn- ^:async check-position-data-watcher
  [file edits check]
  (let [file-id   (:id file)
        library   (assoc file :id (random-uuid))
        page-id   (cthf/current-page-id file)
        store     (ths/setup-store file {:libraries [library]})
        record    (atom [])
        sub       (listen-for-commits store record)
        healed    #(filter (fn [commit] (contains? (:tags commit) :position-data)) @record)
        measure   (atom 0)
        requests  (edits file-id (:id library) page-id)]
    (try
      (await
       (with-position-data-watcher
         store
         (fn [_]
           (swap! measure inc)
           position-data)
         (^:async fn []
           (apply ptk/emit! store requests)
           (await (async/wait-for-store store #(= (count requests) (count @record)) "the source commits"))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for-store store #(seq (healed)) "regenerated position data"))
           (await (async/settle))
           (let [[commit] (healed)
                 calls    @measure]
             (t/is (= position-data
                      (get-in (dsh/lookup-page-objects @store) [(cthi/id :first-text) :position-data])))
             (t/is (= #{:derived/position-data} (:revision-tags commit)))
             (t/is (false? (:save-undo? commit)))
             (check commit)
             (ptk/emit! store ::dps/force-persist)
             (await (async/settle))
             (t/is (= 1 (count (healed))))
             (t/is (= calls @measure) "the watcher does not measure its own commit")))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async wasm-regeneration-keeps-only-the-local-text-cause
  (let [group (random-uuid)
        file  (sample-file)
        file  (-> file
                  (cthf/add-sample-page :other-page)
                  (cths/add-sample-shape :other-text :type :text)
                  (vary-meta assoc :current-page-id (cthf/current-page-id file)))]
    (await
     (check-position-data-watcher
      file
      (fn [file-id library-id page-id]
        [(rename file-id page-id (cthi/id :first-text) group "Text edit")
         (rename file-id page-id (cthi/id :rect) (random-uuid) "Rectangle edit")
         (rename file-id (cthi/id :other-page) (cthi/id :other-text) (random-uuid) "Other page edit")
         (rename library-id page-id (cthi/id :first-text) (random-uuid) "Library edit")])
      (fn [commit]
        (t/is (= group (:revision-undo-group commit)))
        (t/is (not= group (:undo-group commit))))))))

(t/deftest ^:async wasm-regeneration-with-mixed-text-causes-has-no-revision-group
  (await
   (check-position-data-watcher
    (sample-file)
    (fn [file-id _ page-id]
      [(rename file-id page-id (cthi/id :first-text) (random-uuid) "First text edit")
       (rename file-id page-id (cthi/id :second-text) (random-uuid) "Second text edit")])
    (fn [commit]
      (t/is (contains? commit :revision-undo-group))
      (t/is (nil? (:revision-undo-group commit)))))))

(t/deftest ^:async wasm-regeneration-with-an-unknown-version-has-no-revision-group
  (await
   (check-position-data-watcher
    (dissoc (sample-file) :vern)
    (fn [file-id _ page-id]
      [(rename file-id page-id (cthi/id :first-text) (random-uuid) "Text edit")])
    (fn [commit]
      (t/is (nil? (:file-vern commit)))
      (t/is (contains? commit :revision-undo-group))
      (t/is (nil? (:revision-undo-group commit)))))))

(defn- with-manual-flush
  [scenario]
  (let [debounce rx/debounce]
    (mock/with-mocks*
      {rx/debounce (fn [ms stream]
                     ;; Only force-persist may flush the WASM or save buffers.
                     (if (#{1000 3000} ms)
                       (rx/ignore stream)
                       (debounce ms stream)))}
      (scenario))))

(defn- restored-file
  [file]
  (-> file
      (cths/update-shape :first-text :name "Restored text")
      (assoc :vern 1 :revn 6)))

(defn- set-file-id
  [file id]
  (-> file
      (assoc :id id)
      (assoc-in [:data :id] id)))

(defn- get-derived-position-data
  [record]
  (filterv #(contains? (:revision-tags %) :derived/position-data) @record))

(defn- get-position-data-post
  [requests]
  (some (fn [[cmd {:keys [commits] :as params}]]
          (when (= cmd :update-file-v2)
            (when-let [commit (some #(when (some #{:derived/position-data} (:tags %)) %) commits)]
              [params commit])))
        @requests))

(defn- check-derived-position-data
  [store commit vern group text-ids]
  (let [file-id (:current-file-id @store)
        page-id (:current-page-id @store)
        changes (mapv (fn [id]
                        {:type :mod-obj
                         :id id
                         :page-id page-id
                         :operations [{:type :set
                                       :attr :position-data
                                       :val position-data
                                       :ignore-touched true
                                       :ignore-geometry true}]})
                      text-ids)]
    (t/is (= file-id (:file-id commit)))
    (t/is (= vern (:file-vern commit)))
    (t/is (= changes (:redo-changes commit)))
    (t/is (= (mapv (constantly position-data) text-ids)
             (mapv #(thp/shape-attr store file-id page-id % :position-data) text-ids)))
    (t/is (contains? commit :revision-undo-group))
    (t/is (= group (:revision-undo-group commit)))
    (t/is (not (contains? commit ::dch/resolve-revision-undo-group)))
    (t/is (not= group (:undo-group commit)))
    (t/is (= #{:position-data} (:tags commit)))
    (t/is (false? (:save-undo? commit)))
    (t/is (= [] (:undo-changes commit)))
    (t/is (empty? (get-in @store [:workspace-undo :items])))))

(defn- with-position-data-persistence
  [scenario]
  (let [file     (sample-file)
        restored (restored-file file)
        page-id  (cthf/current-page-id file)]
    (with-manual-flush
      (fn []
        (thp/with-persistence
          (^:async fn [{:keys [file-id store] :as fixture}]
            (let [file   (set-file-id file file-id)
                  record (atom [])
                  sub    (listen-for-commits store record)]
              (try
                (ptk/emit! store #(-> %
                                      (assoc :current-page-id page-id
                                             :features #{"components/v2" "render-wasm/v1"}
                                             :profile {:props {:renderer :wasm :workspace-visited true}})
                                      (assoc-in [:files file-id] file)
                                      (dps/file-base-loaded file)))
                (await
                 (with-position-data-watcher
                   store
                   (constantly position-data)
                   #(scenario (assoc fixture :page-id page-id :record record))))
                (finally
                  (rx/dispose! sub)))))
          (fn [cmd {:keys [id revn vern]}]
            (->> (case cmd
                   :get-file (rx/of (set-file-id restored id))
                   :update-file-v2 (rx/of (thp/save-response revn vern))
                   (rx/empty))
                 (rx/observe-on :asap))))))))

(defn- ^:async check-position-data-after-restore
  [{:keys [before-restore after-restore]}]
  (await
   (with-position-data-persistence
     (^:async fn [{:keys [file-id page-id store record requests requests$]}]
       (let [load-id    (:workspace-load-id @store)
             old-group  (random-uuid)
             new-group  (when after-restore (random-uuid))
             before-id  (when before-restore (cthi/id before-restore))
             after-id   (when after-restore (cthi/id after-restore))]
         (when before-id
           (ptk/emit! store (rename file-id page-id before-id old-group "Pending text"))
           (await (async/wait-for-store store #(seq @record) "the old-version edit is observed"))
           (t/is (= [0 old-group] ((juxt :file-vern :undo-group) (first @record)))))

         (ptk/emit! store (dps/reconcile-restored-file {:file-id file-id :vern 1 :label "Version"}))
         (await (async/wait-for-store store #(= 1 (get-in @store [:files file-id :vern]))
                                      "the restore GET installs the new version"))
         (t/is (= [:get-file file-id] ((juxt first #(get-in % [1 :id])) (first @requests))))
         (t/is (= [load-id file-id page-id]
                  ((juxt :workspace-load-id :current-file-id :current-page-id) @store)))
         (t/is (= "Restored text" (thp/shape-name store file-id page-id (cthi/id :first-text))))
         (t/is (empty? (get-derived-position-data record)))

         (when after-id
           (ptk/emit! store (rename file-id page-id after-id new-group "Fresh text"))
           (await (async/wait-for-store store #(= new-group (:undo-group (peek @record)))
                                        "the new-version edit is observed"))
           (t/is (= 1 (:file-vern (peek @record)))))

         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for-store store #(seq (get-derived-position-data record)) "position data regenerates"))
         (let [[commit] (get-derived-position-data record)]
           (check-derived-position-data store commit 1 new-group (into [] (keep identity) [before-id after-id]))
           ;; Persistence can see the first flush before the watcher emits the derived commit.
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for #(get-position-data-post requests) "position data is posted"
                                  {:signal requests$}))
           (let [[params posted] (get-position-data-post requests)]
             (t/is (= [file-id 1] ((juxt :id :vern) params)))
             (t/is (= {:commit-id (:id commit)
                       :base-revn (:base-revn commit)
                       :undo-group new-group
                       :tags [:derived/position-data]
                       :changes (:redo-changes commit)}
                      posted)))
           (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                        "the position-data save settles"))
           (t/is (every? (fn [[cmd params]] (or (not= cmd :update-file-v2) (= 1 (:vern params))))
                         @requests))
           (t/is (= 1 (count (get-derived-position-data record))))))))))

(t/deftest ^:async a-direct-restore-waits-for-position-data-triggered-by-force-persist
  (await
   (with-position-data-persistence
     (^:async fn [{:keys [file-id page-id store record requests requests$]}]
       (await
        (mock/with-mocks*
          {refs/persistence (l/derived :persistence store)
           st/state store}
          (let [text-id (cthi/id :first-text)
                group   (random-uuid)]
            (ptk/emit! store (rename file-id page-id text-id group "Saved text"))
            (ptk/emit! store (dwv/enter-restore (random-uuid)))
            (ptk/emit! store (dwv/confirm-restore (:token (dwv/get-version-controls @store))))
            (await (async/wait-for-store store #(seq (get-derived-position-data record))
                                         "the restore's force-persist regenerates position data"))
            (t/is (not-any? #(= :restore-file-snapshot (first %)) @requests))
            ;; This fixture controls the normal debounce for the follow-up save.
            (ptk/emit! store ::dps/force-persist)
            (await (async/wait-for #(some (fn [[cmd]] (= :restore-file-snapshot cmd)) @requests)
                                   "the restore starts after the position data save"
                                   {:signal requests$}))
            (let [[params posted] (get-position-data-post requests)]
              (t/is (= 0 (:vern params)))
              (t/is (= group (:undo-group posted)))
              (t/is (= :restore-file-snapshot (first (peek @requests))))))))))))

(t/deftest ^:async wasm-regeneration-after-restore-does-not-inherit-the-old-version-cause
  (await (check-position-data-after-restore {:before-restore :first-text})))

(t/deftest ^:async wasm-regeneration-after-restore-inherits-the-new-version-cause
  (await (check-position-data-after-restore {:after-restore :second-text})))

(t/deftest ^:async wasm-regeneration-after-restore-ignores-stale-sources-in-a-mixed-batch
  (await (check-position-data-after-restore {:before-restore :first-text :after-restore :second-text})))

(t/deftest ^:async wasm-regeneration-uses-the-version-installed-before-the-commit-watch
  (let [file         (sample-file)
        file-id      (:id file)
        page-id      (cthf/current-page-id file)
        id           (cthi/id :first-text)
        group        (random-uuid)
        replace-file (ptk/event ::dw/replace-restored-file (restored-file file))
        before-watch (atom nil)
        measured     (atom [])
        store        (ptk/store {:state {:current-file-id file-id
                                         :current-page-id page-id
                                         :permissions {:can-edit true}
                                         :features #{"render-wasm/v1"}
                                         :files {file-id file}}
                                 :on-error #(t/is false (str %))
                                 :on-event (fn [event]
                                             (when (ptk/type? ::dch/commit-changes event)
                                               (when-let [replace @before-watch]
                                                 (reset! before-watch nil)
                                                 (replace))))})
        record       (atom [])
        sub          (listen-for-commits store record)]
    (try
      (await
       (with-manual-flush
         (fn []
           (with-position-data-watcher
             store
             (fn [shape]
               (swap! measured conj (:name shape))
               position-data)
             (^:async fn []
               (let [load-id (:workspace-load-id @store)]
                 (ptk/emit! store (rename file-id page-id id group "Pending text"))
                 (await (async/wait-for-store store #(seq @record) "the old-version edit is observed"))
                 (t/is (= [0 group] ((juxt :file-vern :undo-group) (first @record))))
                 (reset! before-watch
                         #(do
                            (t/is (= ["Pending text"] @measured) "the redo was computed before the restore")
                            (ptk/emit! store replace-file)))
                 (ptk/emit! store ::dps/force-persist)
                 (await (async/wait-for-store store #(seq (get-derived-position-data record))
                                              "position data commits after the restore"))
                 (t/is (nil? @before-watch))
                 (t/is (= load-id (:workspace-load-id @store)))
                 (t/is (= "Restored text" (thp/shape-name store file-id page-id id)))
                 (t/is (= ["Pending text"] @measured))
                 (let [[commit] (get-derived-position-data record)]
                   (check-derived-position-data store commit 1 nil [id]))))))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))
