;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-load-test
  "Tests for opening a file and its linked libraries."
  (:require
   [app.common.time :as ct]
   [app.common.transit :as tr]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.versions :as dwv]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [potok.v2.core :as ptk]))

(t/deftest ^:async opening-without-catch-up-still-loads-two-fresh-resolved-bases
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        page-id    (uuid/next)
        reads      (atom {})
        pending    {:file-id library-id :file-vern 0
                    :redo-changes [{:type :mod-page :id page-id :name "Buffered"}]}
        store      (ptk/store {:state {:current-file-id file-id :workspace-load-id (uuid/next)
                                       :persistence {:buffer [pending]}}
                               :on-error #(t/is false (str %))})
        request    (fn [cmd {:keys [id file-id] :as params}]
                     (case cmd
                       :get-file-libraries (rx/of [{:id library-id :is-indirect false}])
                       :get-file-object-thumbnails (rx/of {})
                       :get-file-fragment (rx/of {:data {:id page-id :name (str file-id)}})
                       :get-file
                       (do
                         (swap! reads assoc id (::rp/cache (meta params)))
                         (rx/of {:id id :vern 0 :revn 4
                                 :data {:pages-index {page-id (tr/->Pointer (uuid/next) {})}}}))))]
    (try
      (await
       (mock/with-mocks*
         {cf/flags #{} rp/cmd! (mock/stub request)}
         (ptk/emit! store (dw/initialize-file (uuid/next) file-id) (#'dw/fetch-libraries file-id #{}))
         (await (a/wait-for-store store #(every? (fn [id] (get-in @store [:files id :data]))
                                                 [file-id library-id])
                                  "the file and library fragments have resolved"))
         (let [files (:files @store)
               order (get-in @store [:persistence :file-order])]
           (t/is (= {file-id "no-store" library-id "no-store"} @reads))
           (t/is (= (str file-id) (get-in files [file-id :data :pages-index page-id :name])))
           (t/is (= "Buffered" (get-in files [library-id :data :pages-index page-id :name])))
           (t/is (= page-id (get-in files [library-id :data :pages-index page-id :id])))
           (t/is (= file-id (get-in files [library-id :library-of])))
           (t/is (every? #(true? (::dps/fresh-file-read (meta %))) (vals files)))
           (t/is (= 4 (get-in order [file-id :covered]) (get-in order [library-id :covered])))
           (t/is (every? :incremental-base (vals order))))))
      (finally (rx/dispose! store)))))

(t/deftest a-reload-cancels-outstanding-opening-library-reads
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        team-id    (uuid/next)
        stream     (rx/subject)
        reads      (rx/subject)
        started    (atom [])
        events     (atom [])
        request    (fn [cmd params]
                     (case cmd
                       :get-file-libraries (rx/of [{:id library-id}])
                       :get-file-object-thumbnails (rx/of {})
                       :get-file (do (swap! started conj (:id params)) reads)))]
    (with-redefs [rp/cmd! (mock/stub request)]
      (let [libraries (ptk/watch (#'dw/fetch-libraries file-id #{}) {} stream)
            sub       (rx/subs! #(swap! events conj (ptk/type %)) libraries)]
        (try
          (t/is (= [library-id] @started))
          (t/is (some #{::dwl/libraries-fetched} @events))
          (rx/push! stream (dw/initialize-workspace team-id file-id))
          (rx/push! reads {:id library-id :revn 0 :vern 0 :data {}})
          (t/is (not-any? #{::dps/linked-library-loaded ::dw/all-libraries-resolved} @events))
          (finally (rx/dispose! sub)))))))

(t/deftest a-library-detached-during-its-read-stays-detached
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        load-id    (uuid/next)
        scope      {:library-consumer file-id :load-id load-id :library-link-id (uuid/next)}
        library    {:id library-id :vern 0 :revn 2 :data {}}
        state      {:current-file-id file-id :workspace-load-id load-id :files {}}]
    (t/is (= state (ptk/update (dps/linked-library-loaded scope library) state)))))

(t/deftest ^:async an-initial-library-load-that-covers-a-notice-checks-for-sync-after-preview
  (let [[file-id library-id load-id page-id shape-id color-id preview-id] (repeatedly 7 uuid/next)
        before   (ct/inst 1000)
        after    (ct/inst 2000)
        consumer {:id file-id :vern 0
                  :data (assoc (thp/file-data page-id shape-id "Live"
                                              :fills [{:fill-color "#224466" :fill-opacity 1
                                                       :fill-color-ref-file library-id :fill-color-ref-id color-id}])
                               :id file-id)}
        library  {:id library-id :vern 0 :revn 3 :modified-at after
                  :data {:id library-id
                         :colors {color-id {:id color-id :name "Accent" :color "#ee0000"
                                            :opacity 1 :modified-at after}}}}
        store    (ptk/store {:state {:current-file-id file-id :workspace-load-id load-id
                                     :workspace-global {:preview-id preview-id}
                                     :workspace-versions {:backup consumer}
                                     :files {file-id (assoc consumer :data {:id file-id})}}
                             :on-error #(t/is false (str %))})
        reply    (rx/subject)
        calls    (atom [])
        checks   (atom [])
        sub      (rx/subs! (fn [event]
                             (when (ptk/type? ::dwl/notify-sync-file event)
                               (swap! checks conj (dwl/assets-need-sync (get-in @store [:files library-id])
                                                                        (get-in @store [:files file-id :data])))))
                           (ptk/input-stream store))]
    (try
      (await
       (mock/with-mocks*
         {cf/flags #{:file-catch-up}
          rp/cmd! (mock/stub
                   (fn [command _]
                     (swap! calls conj command)
                     (case command
                       :get-file-libraries (rx/of [{:id library-id :modified-at before :synced-at before}])
                       :get-file-object-thumbnails (rx/of {})
                       :get-file (rx/observe-on :async reply)
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (ptk/emit! store (#'dw/fetch-libraries file-id #{}))
         (await (a/wait-for #(some #{:get-file} @calls) "wait for the initial library read"))
         (ptk/emit! store (dps/request-catch-up library-id load-id
                                                {:minimum 3 :notice-vern 0 :library-notice true}))
         (rx/push! reply library)
         (await (a/wait-for-store store #(= 3 (get-in @store [:files library-id :revn]))
                                  "the latest library is installed during preview"))
         (await (a/settle))
         (t/is (empty? @checks))
         (ptk/emit! store (dwv/exit-preview))
         (await (a/wait-for-store store #(nil? (get-in @store [:workspace-global :preview-id]))
                                  "return to the live consumer"))
         (await (a/settle))
         (t/is (= 1 (count @checks)))
         (t/is (seq (first @checks)) "the newly loaded asset is offered for sync")
         (t/is (= {:get-file-libraries 1 :get-file-object-thumbnails 1 :get-file 1}
                  (frequencies @calls)))))
      (finally
        (rx/dispose! sub)
        (rx/dispose! store)))))

(t/deftest ^:async a-covered-library-notice-does-not-repeat-a-sync-check-from-current-inventory
  (let [[file-id library-id load-id] (repeatedly 3 uuid/next)
        link-id [load-id (uuid/next)]
        before  (ct/inst 1000)
        after   (ct/inst 2000)
        scope   {:library-consumer file-id :load-id load-id :library-link-id link-id}
        state   {:current-file-id file-id :workspace-load-id load-id
                 :files {file-id {:id file-id :vern 0 :data {}}
                         library-id {:id library-id :library-of file-id :library-link-id link-id
                                     :synced-at before :modified-at after}}}
        notice  (dps/request-catch-up library-id load-id {:minimum 3 :notice-vern 0 :library-notice true})
        file    (with-meta {:id library-id :revn 3 :vern 0 :modified-at after :data {}}
                  {::dps/fresh-file-read true ::dps/direct-file-read true})
        event   (dps/linked-library-loaded scope file)
        state   (ptk/update event (ptk/update notice state))
        events  (atom [])]
    (await (a/observe (ptk/watch event state (rx/empty)) :on-next #(swap! events conj %)))
    (t/is (= 3 (get-in state [:files library-id :revn])))
    (t/is (nil? (get-in state [:persistence :library-catch-up library-id])))
    (t/is (empty? @events) "the inventory already reported the change for the initial sync check")))

(t/deftest ^:async a-thumbnail-response-for-a-former-link-cannot-overwrite-the-current-link
  (let [[file-id library-id load-id thumbnail-id] (repeatedly 4 uuid/next)
        old-link  [load-id (uuid/next)]
        new-link  [load-id (uuid/next)]
        old-reply (rx/subject)
        new-reply (rx/subject)
        calls     (atom [])
        store     (ptk/store {:state {:current-file-id file-id :workspace-load-id load-id
                                      :files {file-id {:id file-id :vern 0 :data {}}
                                              library-id {:id library-id :vern 0 :library-of file-id
                                                          :library-link-id old-link}}}
                              :on-error #(t/is false (str %))})
        recovered (fn [link]
                    (ptk/event ::dwl/recovered-changes
                               {:file-id file-id :load-id load-id :vern 0
                                :library-id library-id :library-vern 0
                                :library-consumer file-id :library-link-id link
                                :thumbnails true}))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub (fn [_ source] source))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (swap! calls conj [command params])
                     (rx/observe-on :async (if (= 1 (count @calls)) old-reply new-reply))))}
         (ptk/emit! store (recovered old-link))
         (await (a/wait-for #(= 1 (count @calls)) "the old link starts its thumbnail read"))
         (ptk/emit! store #(assoc-in % [:files library-id :library-link-id] new-link)
                    (recovered new-link))
         (await (a/wait-for #(= 2 (count @calls)) "the new link starts its own thumbnail read"))
         (rx/push! new-reply {thumbnail-id "current"})
         (await (a/wait-for-store store #(= "current" (get-in @store [:thumbnails thumbnail-id :uri]))
                                  "the current link installs its response"))
         (rx/push! old-reply {thumbnail-id "stale"})
         (await (a/settle))
         (t/is (= "current" (get-in @store [:thumbnails thumbnail-id :uri])))))
      (finally (rx/dispose! store)))))

(t/deftest reopening-finishes-queued-component-effects-before-a-buffered-deletion
  (let [file-id      (uuid/next)
        page-id      (uuid/next)
        shape-id     (uuid/next)
        frame-id     (uuid/next)
        component-id (uuid/next)
        frame        (cts/setup-shape {:id frame-id :type :frame :shapes [shape-id]
                                       :component-id component-id :component-file file-id
                                       :component-root true :main-instance true})
        data         (-> (thp/file-data page-id shape-id "Child" :parent-id frame-id :frame-id frame-id)
                         (assoc-in [:pages-index page-id :objects uuid/zero :shapes] [frame-id])
                         (assoc-in [:pages-index page-id :objects frame-id] frame)
                         (assoc-in [:components component-id] {:id component-id :main-instance-id frame-id}))
        file         {:id file-id :vern 0 :revn 0 :data data}
        entry-id     (uuid/next)
        confirmed-id (uuid/next)
        confirmed    {:type :mod-page :id page-id :name "Already saved"}
        edit         (thp/set-attr page-id shape-id :opacity 0.5)
        deletion     {:type :del-obj :page-id page-id :id shape-id}
        pending      {:queue [confirmed-id entry-id]
                      :index {confirmed-id {:file-id file-id :file-vern 0 :confirmed true
                                            :commits [{:redo-changes [confirmed]}]}
                              entry-id {:file-id file-id :file-vern 0 :commits [{:redo-changes [edit]}]}}
                      :buffer [{:file-id file-id :file-vern 0 :redo-changes [deletion]}]}
        loaded       (ptk/update (#'dw/bundle-fetched {:file file :file-id file-id :thumbnails {}})
                                 {:persistence pending})
        restored     (get-in loaded [:files file-id :data])]
    (t/is (= "Page" (get-in restored [:pages-index page-id :name]))
          "the confirmed prefix cannot overwrite a later page name")
    (t/is (some? (get-in restored [:components component-id :modified-at]))
          "the edit marks its component while the child still exists")
    (t/is (nil? (get-in restored [:pages-index page-id :objects shape-id])))))

(defn- error-of-type
  [type]
  (ex-info "http error" {:type type}))

(t/deftest broken-library-error-only-for-backend-errors
  ;; the backend failed to load the library file
  (t/is (true? (dwl/broken-library-error? (error-of-type :server-error))))
  ;; transient or transport errors never disconnect a library
  (doseq [type [:network :offline :bad-gateway :service-unavailable
                :gateway-error :rate-limit nil]]
    (t/is (false? (dwl/broken-library-error? (error-of-type type)))
          (str "type " type)))
  (t/is (false? (dwl/broken-library-error? (js/Error. "boom")))))

(defn- watch-events
  "Synchronously collects the events the watch of `event` emits."
  [event state]
  (let [events (atom [])]
    (->> (ptk/watch event state (rx/empty))
         (rx/subs! #(swap! events conj %)))
    @events))

(t/deftest library-load-failed-disconnects-a-direct-library
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        library    {:id library-id :name "Broken" :is-indirect false}
        events     (watch-events (dwl/library-load-failed file-id library (error-of-type :server-error))
                                 {})]
    ;; the library is unlinked from the file and the user is told
    (t/is (= [::dwl/detach-library :app.main.data.notifications/show]
             (mapv ptk/type events)))))

(t/deftest library-load-failed-drops-an-indirect-library
  (let [file-id    (uuid/next)
        library-id (uuid/next)
        other-id   (uuid/next)
        library    {:id library-id :name "Broken" :is-indirect true}
        state      {:files {library-id {:id library-id}
                            other-id   {:id other-id}}}
        events     (watch-events (dwl/library-load-failed file-id library (error-of-type :server-error))
                                 state)]
    ;; an indirect library is not linked to the file: only drop it from the state
    (t/is (= 1 (count events)))
    (t/is (= {other-id {:id other-id}}
             (:files (ptk/update (first events) state))))))

(defn- apply-updates
  [state events]
  (reduce (fn [state event]
            (if (satisfies? ptk/UpdateEvent event)
              (ptk/update event state)
              state))
          state
          events))

(t/deftest fresh-empty-inventory-removes-stale-libraries-for-the-consumer
  (let [source (uuid/next)
        load-id (uuid/next)
        stale  (uuid/next)
        other  (uuid/next)
        state  {:current-file-id source
                :workspace-load-id load-id
                :files {source {:id source}
                        stale {:id stale :library-of source}
                        other {:id other :library-of :other-source}}}
        result (ptk/update (dwl/libraries-fetched source load-id [] {}) state)]
    (t/is (= #{source other} (set (keys (:files result)))))))

(t/deftest fresh-inventory-preserves-an-indirect-dependency
  (let [source   (uuid/next)
        load-id  (uuid/next)
        removed  (uuid/next)
        retained (uuid/next)
        state    {:current-file-id source
                  :workspace-load-id load-id
                  :files {removed {:id removed :library-of source}
                          retained {:id retained :library-of source :is-indirect false}}}
        result   (ptk/update (dwl/libraries-fetched source load-id [{:id retained :is-indirect true}] {}) state)]
    (t/is (not (contains? (:files result) removed)))
    (t/is (true? (get-in result [:files retained :is-indirect])))))

(t/deftest stale-unlink-inventory-does-not-update-a-relinked-library
  (let [source   (uuid/next)
        load-id  (uuid/next)
        library  (uuid/next)
        old-link [load-id (uuid/next)]
        new-link [load-id (uuid/next)]
        file     {:id library
                  :library-of source
                  :library-link-id new-link
                  :is-indirect false
                  :synced-at :current
                  :data {:components {}}}
        state    {:current-file-id source
                  :workspace-load-id load-id
                  :files {library file}}
        event    (dwl/cleanup-unlinked-libraries
                  source load-id {library old-link} nil
                  [{:id library :is-indirect true :synced-at :stale}])
        result   (ptk/update event state)]
    (t/is (= file (get-in result [:files library])))))

(t/deftest ^:async reopening-with-an-empty-inventory-removes-former-dependencies
  (let [source  (uuid/next)
        load-id (uuid/next)
        stale   (uuid/next)
        events  (atom [])
        state   {:current-file-id source
                 :workspace-load-id load-id
                 :files {source {:id source}
                         stale {:id stale :library-of source :data {:components {}}}}}]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub (fn [_ _] (rx/of [])))}
       (await (a/observe (ptk/watch (#'dw/fetch-libraries source #{}) state (rx/empty))
                         :on-next #(swap! events conj %)))))
    (t/is (= #{source}
             (set (keys (refs/select-libraries (:files (apply-updates state @events)) source)))))))

(t/deftest marked-loaded-library-remains-selectable-by-its-consumer
  (let [source  (uuid/next)
        library (uuid/next)
        marked  {:id library :library-of source :deleted-at (js/Date.)
                 :data {:components {:component {:name "Asset"}}}}
        files   {source {:id source} library marked}]
    (t/is (= marked (get (refs/select-libraries files source) library)))
    (t/is (nil? (get (refs/select-libraries files (uuid/next)) library)))))

(t/deftest ^:async workspace-loads-a-deleted-library-and-fragments-through-the-source
  (let [source   (uuid/next)
        library  (uuid/next)
        load-id  (uuid/next)
        page     (uuid/next)
        fragment (uuid/next)
        synced   (js/Date.)
        features #{"fdata/pointer-map"}
        events   (atom [])
        failure  (atom nil)
        calls    (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! calls conj [command params])
                   (case command
                     :get-file-libraries (rx/of [{:id library :deleted-at synced
                                                  :synced-at synced :is-indirect true}])
                     :get-linked-library (rx/of {:id library :deleted-at synced :revn 4 :vern 0
                                                 :data {:pages-index {page (tr/->Pointer fragment {})}}})
                     :get-linked-library-fragment (rx/of {:data {:id page :objects {}}})
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (await (a/observe (ptk/watch (#'dw/fetch-libraries source features)
                                    {:current-file-id source :workspace-load-id load-id}
                                    (rx/empty))
                         :on-next #(swap! events conj %)
                         :on-error #(reset! failure %)))))
    (t/is (nil? @failure))
    (t/is (= [[:get-file-libraries {:file-id source :include-deleted-libraries true}]
              [:get-linked-library {:file-id source :library-id library :features features}]
              [:get-linked-library-fragment {:file-id source :library-id library :fragment-id fragment}]]
             @calls))
    (t/is (= ::dw/all-libraries-resolved (ptk/type (last @events))))
    (t/is (= "no-store" (::rp/cache (meta (get-in @calls [1 1])))))
    (let [pending {:file-id library :file-vern 0
                   :redo-changes [{:type :mod-page :id page :name "Buffered"}]}
          state {:current-file-id source :workspace-load-id load-id :persistence {:buffer [pending]}}
          state (apply-updates state @events)
          file  (get-in state [:files library])
          event (dps/request-catch-up library load-id {:minimum 5 :notice-vern 0 :library-notice true})
          after (ptk/update event state)
          reads (atom [])]
      (t/is (= source (:library-of file)))
      (t/is (= synced (:synced-at file)))
      (t/is (true? (:is-indirect file)))
      (t/is (true? (::dps/fresh-file-read (meta file))))
      (t/is (not (get-in state [:persistence :file-order library :incremental-base])))
      (await (a/observe (ptk/watch event after (rx/empty)) :on-next #(swap! reads conj %)))
      (t/is (empty? @reads) "a marked dependency stays on the P10 read path")
      (t/is (= {:id page :objects {}} (get-in file [:data :pages-index page]))))))

(t/deftest ^:async workspace-keeps-the-active-library-path-with-a-legacy-list
  (let [source  (uuid/next)
        library (uuid/next)
        load-id (uuid/next)
        events  (atom [])
        calls   (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! calls conj [command params])
                   (case command
                     :get-file-libraries (rx/of [{:id library :is-indirect false}])
                     :get-file (rx/of {:id library :data {:name "Library"}})
                     :get-file-object-thumbnails (rx/of {}))))}
       (await (a/observe (ptk/watch (#'dw/fetch-libraries source #{})
                                    {:current-file-id source :workspace-load-id load-id}
                                    (rx/empty))
                         :on-next #(swap! events conj %)))))
    (t/is (= #{[:get-file-libraries {:file-id source :include-deleted-libraries true}]
               [:get-file {:id library :features #{}}]
               [:get-file-object-thumbnails {:file-id library :tag "component"}]}
             (set @calls)))
    (t/is (= 3 (count @calls)))
    (t/is (= ::dw/all-libraries-resolved (ptk/type (last @events))))
    (t/is (= "Library" (get-in (apply-updates {:current-file-id source :workspace-load-id load-id} @events)
                               [:files library :data :name])))))

(t/deftest ^:async workspace-drops-a-deleted-library-when-its-fragment-loses-access
  (let [source   (uuid/next)
        library  (uuid/next)
        load-id  (uuid/next)
        fragment (uuid/next)
        marked   (js/Date.)
        events   (atom [])
        failure  (atom nil)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command _params]
                   (case command
                     :get-file-libraries (rx/of [{:id library :deleted-at marked}])
                     :get-linked-library (rx/of {:id library
                                                 :data {:components (tr/->Pointer fragment {})}})
                     :get-linked-library-fragment (rx/throw (error-of-type :not-found))
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (await (a/observe (ptk/watch (#'dw/fetch-libraries source #{})
                                    {:current-file-id source :workspace-load-id load-id}
                                    (rx/empty))
                         :on-next #(swap! events conj %)
                         :on-error #(reset! failure %)))))
    (t/is (nil? @failure))
    (t/is (= ::dw/all-libraries-resolved (ptk/type (last @events))))
    (let [failed (first (filter (ptk/type? ::dwl/library-load-failed) @events))
          state  (apply-updates {:current-file-id source :workspace-load-id load-id}
                                (take 1 @events))
          drops  (when failed (watch-events failed state))]
      (t/is (= [::dwl/drop-broken-library] (mapv ptk/type drops)))
      (t/is (not (contains? (:files (apply-updates state drops)) library))))))

(t/deftest ^:async missing-library-thumbnails-do-not-cancel-the-file-load
  (let [source  (uuid/next)
        library (uuid/next)
        load-id (uuid/next)
        events  (atom [])]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command _params]
                   (case command
                     :get-file-libraries (rx/of [{:id library}])
                     :get-file (rx/of {:id library :data {:name "Library"}})
                     :get-file-object-thumbnails (rx/throw (error-of-type :not-found)))))}
       (await (a/observe (ptk/watch (#'dw/fetch-libraries source #{})
                                    {:current-file-id source :workspace-load-id load-id}
                                    (rx/empty))
                         :on-next #(swap! events conj %)))))
    (t/is (= ::dw/all-libraries-resolved (ptk/type (last @events))))
    (t/is (= "Library" (get-in (apply-updates {:current-file-id source :workspace-load-id load-id} @events)
                               [:files library :data :name])))))

(t/deftest ^:async workspace-reloads-the-whole-library-when-a-direct-fragment-loses-access
  (let [source    (uuid/next)
        library   (uuid/next)
        page      (uuid/next)
        before    (uuid/next)
        after     (uuid/next)
        marked    (js/Date.)
        synced    (js/Date.)
        fragments (rx/subject)
        thumbs    (rx/subject)
        calls     (atom [])
        errors    (atom [])
        events    (atom [])
        store     (ptk/store {:state {:current-file-id source :workspace-load-id (uuid/next)}
                              :on-event #(swap! events conj (ptk/type %))
                              :on-error #(swap! errors conj %)})]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (let [first-list? (not (some #(= :get-file-libraries (first %)) @calls))]
                     (swap! calls conj [command params])
                     (case command
                       :get-file-libraries (rx/of (if first-list?
                                                    [{:id library :is-indirect false}]
                                                    [{:id library :is-indirect true :deleted-at marked
                                                      :synced-at synced}]))
                       :get-file (rx/of {:id library :revn 1
                                         :data {:name "Old" :pages-index {page (tr/->Pointer before {})}}})
                       :get-file-fragment (rx/observe-on :async fragments)
                       :get-linked-library (rx/of {:id library :revn 2 :deleted-at marked
                                                   :data {:name "Latest" :pages-index {page (tr/->Pointer after {})}}})
                       :get-linked-library-fragment (rx/of {:data {:id page :name "Latest page" :objects {}}})
                       :get-file-object-thumbnails (rx/observe-on :async thumbs)
                       (rx/throw (ex-info "Unexpected RPC" {:command command}))))))}
       (ptk/emit! store (#'dw/fetch-libraries source #{}))
       (rx/error! fragments (error-of-type :not-found))
       (await (a/wait-for #(or (= "Latest" (get-in @store [:files library :data :name]))
                               (seq @errors))
                          "library loaded through its consumer"))
       (rx/push! thumbs {:late "late thumbnail"})
       (rx/end! thumbs)
       (await (a/wait-for #(or (some #{::dw/all-libraries-resolved} @events) (seq @errors))
                          "library resolution complete"))
       (t/is (empty? @errors))
       (t/is (some #{::dw/all-libraries-resolved} @events))
       (t/is (= [[:get-file-fragment {:file-id library :fragment-id before}]
                 [:get-linked-library-fragment {:file-id source :library-id library :fragment-id after}]]
                (filterv #(contains? #{:get-file-fragment :get-linked-library-fragment} (first %)) @calls)))
       (t/is (= [[:get-file-libraries {:file-id source :include-deleted-libraries true}]
                 [:get-file-libraries {:file-id source :include-deleted-libraries true}]]
                (filterv #(= :get-file-libraries (first %)) @calls)))
       (t/is (= {:name "Latest" :pages-index {page {:id page :name "Latest page" :objects {}}}}
                (get-in @store [:files library :data])))
       (t/is (= {:is-indirect true :deleted-at marked :synced-at synced}
                (select-keys (get-in @store [:files library]) [:is-indirect :deleted-at :synced-at])))
       (t/is (nil? (get-in @store [:thumbnails :late])))))))

(defn- opening-store
  [source]
  (let [errors (atom [])
        events (atom [])
        store  (ptk/store {:state {:current-file-id source :workspace-load-id (uuid/next)}
                           :on-event #(swap! events conj (ptk/type %))
                           :on-error #(swap! errors conj %)})]
    {:store store
     :errors errors
     :events events
     :finished? #(or (some #{::dw/all-libraries-resolved} @events) (seq @errors))}))

(t/deftest ^:async workspace-retries-an-active-library-with-a-fresh-direct-file-and-fragments
  (let [source   (uuid/next)
        library  (uuid/next)
        fragment (uuid/next)
        read     (rx/subject)
        lists    (atom 0)
        gets     (atom [])
        {:keys [store errors finished?]} (opening-store source)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (case command
                     :get-file-libraries (do (swap! lists inc) (rx/of [{:id library :is-indirect false}]))
                     :get-file (if (= 1 (count (swap! gets conj params)))
                                 (rx/observe-on :async read)
                                 (rx/of {:id library :revn 2 :data {:components (tr/->Pointer fragment {})}}))
                     :get-file-fragment (do
                                          (t/is (= {:file-id library :fragment-id fragment} params))
                                          (rx/of {:data {:asset {:name "Current asset"}}}))
                     :get-file-object-thumbnails (rx/of {})
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (ptk/emit! store (#'dw/fetch-libraries source #{}))
       (rx/error! read (error-of-type :not-found))
       (await (a/wait-for finished? "the active direct retry completes"))
       (t/is (empty? @errors))
       (t/is (= 2 @lists))
       (t/is (= ["no-store" "no-store"] (mapv (comp ::rp/cache meta) @gets)))
       (t/is (= "Current asset" (get-in @store [:files library :data :components :asset :name])))))))

(t/deftest ^:async workspace-drops-only-the-missing-dependency-after-a-successful-inventory
  (let [source    (uuid/next)
        missing   (uuid/next)
        retained  (uuid/next)
        read      (rx/subject)
        inventory (rx/subject)
        lists     (atom 0)
        calls     (atom [])
        {:keys [store errors events finished?]} (opening-store source)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! calls conj command)
                   (case command
                     :get-file-libraries (if (= 1 (swap! lists inc))
                                           (rx/of [{:id missing :is-indirect false} {:id retained}])
                                           (rx/observe-on :async inventory))
                     :get-file (if (= missing (:id params))
                                 (rx/observe-on :async read)
                                 (rx/of {:id retained :data {:name "Other library"}}))
                     :get-file-object-thumbnails (rx/of {})
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (ptk/emit! store (#'dw/fetch-libraries source #{}))
       (rx/error! read (error-of-type :not-found))
       (await (a/wait-for #(or (= 2 @lists) (seq @errors)) "the inventory is refreshed"))
       (t/is (not (some #{::dw/all-libraries-resolved} @events)))
       ;; A refresh for one dependency must not reconcile the rest of the opening.
       (rx/push! inventory [])
       (rx/end! inventory)
       (await (a/wait-for finished? "library resolution complete"))
       (t/is (empty? @errors))
       (t/is (some #{::dw/all-libraries-resolved} @events))
       (t/is (not (contains? (:files @store) missing)))
       (t/is (= "Other library" (get-in @store [:files retained :data :name])))
       (t/is (= 2 (count (filter #{:get-file} @calls))))
       (t/is (not (some #{:unlink-file-from-library} @calls)))))))

(t/deftest ^:async workspace-shares-the-in-flight-inventory-and-does-not-retry-a-second-miss
  (let [source    (uuid/next)
        first-id  (uuid/next)
        second-id (uuid/next)
        first-rpc (rx/subject)
        other-rpc (rx/subject)
        inventory (rx/subject)
        active    [{:id first-id :is-indirect false} {:id second-id :is-indirect false}]
        refreshed (assoc-in active [1 :deleted-at] (js/Date.))
        lists     (atom 0)
        direct    (atom {})
        retries   (atom [])
        calls     (atom [])
        {:keys [store errors events finished?]} (opening-store source)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! calls conj command)
                   (case command
                     :get-file-libraries (if (= 1 (swap! lists inc))
                                           (rx/of active)
                                           (rx/observe-on :async inventory))
                     :get-file (let [id (:id params)
                                     n  (get (swap! direct update id (fnil inc 0)) id)]
                                 (t/is (= "no-store" (::rp/cache (meta params))))
                                 (if (= 1 n)
                                   (rx/observe-on :async (if (= first-id id) first-rpc other-rpc))
                                   (do (swap! retries conj [command id])
                                       (rx/throw (error-of-type :not-found)))))
                     :get-linked-library (do (swap! retries conj [command (:library-id params)])
                                             (rx/throw (error-of-type :not-found)))
                     :get-file-object-thumbnails (rx/of {})
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (ptk/emit! store (#'dw/fetch-libraries source #{}))
       (rx/error! first-rpc (error-of-type :not-found))
       (rx/error! other-rpc (error-of-type :not-found))
       (await (a/wait-for #(or (= 2 @lists) (seq @errors)) "both reads have missed before the refresh returns"))
       (rx/push! inventory refreshed)
       (rx/end! inventory)
       (await (a/wait-for finished? "both one-shot retries resolve"))
       (t/is (empty? @errors))
       (t/is (some #{::dw/all-libraries-resolved} @events))
       (t/is (= 2 @lists))
       (t/is (= {first-id 2 second-id 1} @direct))
       (t/is (= #{[:get-file first-id] [:get-linked-library second-id]} (set @retries)))
       (t/is (= 2 (count @retries)))
       (t/is (empty? (:files @store)))
       (t/is (not (some #{:unlink-file-from-library} @calls)))))))

(t/deftest ^:async workspace-propagates-an-inventory-error-without-disconnecting-the-library
  (let [source    (uuid/next)
        library   (uuid/next)
        read      (rx/subject)
        inventory (rx/subject)
        cause     (error-of-type :server-error)
        lists     (atom 0)
        calls     (atom [])
        {:keys [store errors events]} (opening-store source)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command _]
                   (swap! calls conj command)
                   (case command
                     :get-file-libraries (if (= 1 (swap! lists inc))
                                           (rx/of [{:id library :is-indirect false}])
                                           (rx/observe-on :async inventory))
                     :get-file (rx/observe-on :async read)
                     :get-file-object-thumbnails (rx/of {})
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (ptk/emit! store (#'dw/fetch-libraries source #{}))
       (rx/error! read (error-of-type :not-found))
       (await (a/wait-for #(or (= 2 @lists) (seq @errors)) "the inventory is refreshed"))
       (rx/error! inventory cause)
       (await (a/wait-for #(seq @errors) "the inventory error reaches the operation's handler"))
       (t/is (= [cause] @errors))
       (t/is (contains? (:files @store) library))
       (t/is (not (some #{::dwl/library-load-failed ::dw/all-libraries-resolved} @events)))
       (t/is (not (some #{:unlink-file-from-library} @calls)))))))

(t/deftest ^:async workspace-reload-cancels-recovery-before-starting-the-retry
  (let [source    (uuid/next)
        library   (uuid/next)
        read      (rx/subject)
        inventory (rx/subject)
        lists     (atom 0)
        calls     (atom [])
        next-file {:id library :name "From the new opening"}
        {:keys [store errors events]} (opening-store source)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command _]
                   (swap! calls conj command)
                   (case command
                     :get-file-libraries (if (= 1 (swap! lists inc))
                                           (rx/of [{:id library}])
                                           (rx/observe-on :async inventory))
                     :get-file (rx/observe-on :async read)
                     :get-file-object-thumbnails (rx/of {})
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (ptk/emit! store (#'dw/fetch-libraries source #{}))
       (rx/error! read (error-of-type :not-found))
       (await (a/wait-for #(or (= 2 @lists) (seq @errors)) "the old opening is refreshing"))
       (ptk/emit! store (ptk/reify ::dw/initialize-workspace
                          ptk/UpdateEvent
                          (update [_ state]
                            (assoc state :workspace-load-id (uuid/next) :files {library next-file}))))
       (rx/push! inventory [{:id library :deleted-at (js/Date.)}])
       (rx/end! inventory)
       (await (a/settle))
       (t/is (= next-file (get-in @store [:files library])))
       (t/is (not (some #{:get-linked-library} @calls)))
       (t/is (not (some #{::dw/all-libraries-resolved} @events)))
       (t/is (empty? @errors))))))

(t/deftest ^:async unlink-keeps-a-deleted-library-that-is-still-reachable
  (let [source    (uuid/next)
        direct    (uuid/next)
        retained  (uuid/next)
        detached  (uuid/next)
        load-id   (uuid/next)
        marked    (js/Date.)
        listing   (atom nil)
        file      (fn [id] {:id id :library-of source :deleted-at marked
                            :library-link-id [load-id id]})
        state     {:current-file-id source
                   :workspace-load-id load-id
                   :files {source {:id source}
                           direct (file direct)
                           retained (file retained)
                           detached (file detached)}}
        store     (ptk/store {:state state})]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command params]
                     (->> (case command
                            :unlink-file-from-library (rx/of nil)
                            :get-file-libraries (do
                                                  (reset! listing params)
                                                  (rx/of [(file retained)])))
                          (rx/observe-on :asap))))}
         (ptk/emit! store (dwl/unlink-file-from-library source direct))
         (await (a/wait-for-store store #(nil? (get-in @store [:files direct])) "the direct route is removed"))
         (t/is (= {:file-id source :include-deleted-libraries true} @listing))
         (t/is (= #{source retained} (set (keys (:files @store)))))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async unlink-keeps-the-loaded-data-when-a-direct-library-becomes-indirect
  (let [source  (uuid/next)
        library (uuid/next)
        load-id (uuid/next)
        marked  (js/Date.)
        data    {:components {}}
        state   {:current-file-id source
                 :workspace-load-id load-id
                 :files {library {:id library
                                  :library-of source
                                  :library-link-id [load-id library]
                                  :is-indirect false
                                  :deleted-at marked
                                  :data data}}}
        store   (ptk/store {:state state})]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _params]
                     (->> (case command
                            :unlink-file-from-library (rx/of nil)
                            :get-file-libraries (rx/of [{:id library :is-indirect true :deleted-at marked}]))
                          (rx/observe-on :asap))))}
         (ptk/emit! store (dwl/unlink-file-from-library source library))
         (await (a/wait-for-store store #(true? (get-in @store [:files library :is-indirect]))
                                  "the remaining indirect route is recorded"))
         (let [file (get-in @store [:files library])]
           (t/is (= data (:data file)))
           (t/is (= [load-id library] (:library-link-id file))))))
      (finally
        (rx/dispose! store)))))
