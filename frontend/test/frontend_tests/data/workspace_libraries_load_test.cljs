;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-load-test
  "Tests for a library of the open file that fails to load."
  (:require
   [app.common.transit :as tr]
   [app.common.uuid :as uuid]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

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
                     :get-linked-library (rx/of {:id library :deleted-at synced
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
    (let [file (get-in (apply-updates {:current-file-id source :workspace-load-id load-id} @events)
                       [:files library])]
      (t/is (= source (:library-of file)))
      (t/is (= synced (:synced-at file)))
      (t/is (true? (:is-indirect file)))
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
       (t/is (= [nil "no-store"] (mapv (comp ::rp/cache meta) @gets)))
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
                     :get-file (if (= "no-store" (::rp/cache (meta params)))
                                 (do (swap! retries conj [command (:id params)])
                                     (rx/throw (error-of-type :not-found)))
                                 (rx/observe-on :async (if (= first-id (:id params)) first-rpc other-rpc)))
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
