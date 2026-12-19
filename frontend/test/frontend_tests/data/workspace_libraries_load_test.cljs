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
        result (ptk/update (dwl/libraries-fetched source load-id []) state)]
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
        result   (ptk/update (dwl/libraries-fetched source load-id [{:id retained :is-indirect true}]) state)]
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
                  source load-id {library old-link}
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

(t/deftest ^:async unlink-keeps-a-deleted-library-that-is-still-reachable
  (let [source    (uuid/next)
        direct    (uuid/next)
        retained  (uuid/next)
        detached  (uuid/next)
        load-id   (uuid/next)
        marked    (js/Date.)
        events    (atom [])
        listing   (atom nil)
        file      (fn [id] {:id id :library-of source :deleted-at marked
                            :library-link-id [load-id id]})
        state     {:current-file-id source
                   :workspace-load-id load-id
                   :files {source {:id source}
                           direct (file direct)
                           retained (file retained)
                           detached (file detached)}}
        unlink    (dwl/unlink-file-from-library source direct)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (case command
                     :unlink-file-from-library (rx/of nil)
                     :get-file-libraries (do
                                           (reset! listing params)
                                           (rx/of [(file retained)])))))}
       (await (a/observe (ptk/watch unlink state (rx/empty))
                         :on-next #(swap! events conj %)))))
    (t/is (= {:file-id source :include-deleted-libraries true} @listing))
    (t/is (= #{source retained}
             (set (keys (:files (apply-updates state @events))))))))

(t/deftest ^:async unlink-keeps-the-loaded-data-when-a-direct-library-becomes-indirect
  (let [source  (uuid/next)
        library (uuid/next)
        load-id (uuid/next)
        marked  (js/Date.)
        data    {:components {}}
        events  (atom [])
        state   {:current-file-id source
                 :workspace-load-id load-id
                 :files {library {:id library
                                  :library-of source
                                  :library-link-id [load-id library]
                                  :is-indirect false
                                  :deleted-at marked
                                  :data data}}}
        unlink  (dwl/unlink-file-from-library source library)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command _params]
                   (case command
                     :unlink-file-from-library (rx/of nil)
                     :get-file-libraries (rx/of [{:id library :is-indirect true :deleted-at marked}]))))}
       (await (a/observe (ptk/watch unlink state (rx/empty))
                         :on-next #(swap! events conj %)))))
    (let [file (get-in (apply-updates state @events) [:files library])]
      (t/is (= data (:data file)))
      (t/is (true? (:is-indirect file))))))
