;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-load-test
  "Tests for a library of the open file that fails to load."
  (:require
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.transit :as tr]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.util.i18n :as i18n]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as a]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(defn- error-of-type
  [type]
  (ex-info "http error" {:type type}))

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
    (t/is (= [[:get-file-libraries {:file-id source}]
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
    (t/is (= #{[:get-file-libraries {:file-id source}]
               [:get-file {:id library :features #{}}]
               [:get-file-object-thumbnails {:file-id library :tag "component"}]}
             (set @calls)))
    (t/is (= 3 (count @calls)))
    (t/is (= ::dw/all-libraries-resolved (ptk/type (last @events))))
    (t/is (= "Library" (get-in (apply-updates {:current-file-id source :workspace-load-id load-id} @events)
                               [:files library :data :name])))))

(defn- opening-store
  ([source] (opening-store source nil))
  ([source state]
   (let [errors (atom [])
         events (atom [])
         store  (ptk/store {:state (merge {:current-file-id source :workspace-load-id (uuid/next)}
                                          state)
                            :on-event #(swap! events conj (ptk/type %))
                            :on-error #(swap! errors conj %)})]
     {:store store
      :errors errors
      :events events
      :finished? #(or (some #{::dw/all-libraries-resolved} @events) (seq @errors))})))

(def ^:private opening-steps
  [::dwl/libraries-fetched ::dw/check-libraries-synchronization ::dw/all-libraries-resolved])

(defn- observed-opening-steps
  [events]
  (filterv (set opening-steps) @events))

(t/deftest ^:async an-initial-inventory-failure-is-not-an-empty-inventory
  (let [source  (uuid/next)
        library (uuid/next)
        known   {:id library :library-of source :data {:name "Loaded"}}
        {:keys [store errors events finished?]} (opening-store source {:files {library known}})]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (case command
                       :get-file-libraries (rx/observe-on :async (rx/throw (error-of-type :network))))))}
         (ptk/emit! store (#'dw/fetch-libraries source #{}))
         (await (a/wait-for finished? "the failed inventory settles"))
         (t/is (empty? @errors))
         (t/is (= [::dw/all-libraries-resolved] (observed-opening-steps events)))
         (t/is (= known (get-in @store [:files library])))
         (t/is (= 1 (count (filter #{::ntf/show} @events))))
         (t/is (= (i18n/tr "workspace.libraries.inventory-load-failed") (get-in @store [:notification :content])))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async exhausted-network-retries-do-not-cancel-a-pending-library-or-release-the-opening-early
  (let [source   (uuid/next)
        broken   (uuid/next)
        valid    (uuid/next)
        pending  (rx/subject)
        attempts (atom 0)
        {:keys [store errors events finished?]} (opening-store source)]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (rx/of [{:id broken :name "Broken"} {:id valid}])
                       :get-file (if (= broken (:id params))
                                   (rp/with-retry #(do (swap! attempts inc) (rx/throw (error-of-type :network)))
                                     {:base-delay-ms 0})
                                   (rx/observe-on :async pending))
                       :get-file-object-thumbnails (rx/of {}))))}
         (ptk/emit! store (#'dw/fetch-libraries source #{}))
         (await (a/wait-for #(or (seq @errors) (some #{::ntf/show} @events)) "the retry budget runs out"))
         (t/is (= (inc (:max-retries rp/default-retry-config)) @attempts))
         (t/is (= [::dwl/libraries-fetched] (observed-opening-steps events)))
         (rx/push! pending {:id valid :data {:name "Other"}})
         (rx/end! pending)
         (await (a/wait-for finished? "the last library finishes"))
         (t/is (empty? @errors))
         (t/is (= "Other" (get-in @store [:files valid :data :name])))
         (t/is (nil? (get-in @store [:files broken])))
         (t/is (= 1 (count (filter #{::ntf/show} @events))))
         (t/is (= opening-steps (observed-opening-steps events)))))
      (finally
        (rx/dispose! store)))))

(defn- ^:async check-thumbnail-failure
  [first?]
  (let [source  (uuid/next)
        library (uuid/next)
        content (rx/subject)
        thumbs  (rx/subject)
        fail    #(rx/error! thumbs (error-of-type :server-error))
        {:keys [store errors events finished?]} (opening-store source)]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (case command
                       :get-file-libraries (rx/of [{:id library}])
                       :get-file (rx/observe-on :async (rx/take 1 content))
                       :get-file-object-thumbnails (rx/observe-on :async thumbs))))}
         (ptk/emit! store (#'dw/fetch-libraries source #{}))
         (when first?
           (fail)
           (await (a/settle))
           (t/is (= [::dwl/libraries-fetched] (observed-opening-steps events))))
         (rx/push! content {:id library :data {:name "Valid"}})
         (when-not first?
           (await (a/wait-for-store store #(some? (get-in @store [:files library :data])) "the library installs"))
           (t/is (= [::dwl/libraries-fetched] (observed-opening-steps events)))
           (fail))
         (await (a/wait-for finished? "the thumbnail and content branches finish"))
         (t/is (empty? @errors))
         (t/is (= "Valid" (get-in @store [:files library :data :name])))
         (t/is (not-any? #{::ntf/show} @events))
         (t/is (= opening-steps (observed-opening-steps events)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async failed-thumbnails-do-not-cancel-pending-content
  (await (check-thumbnail-failure true)))

(t/deftest ^:async failed-thumbnails-do-not-invalidate-installed-content
  (await (check-thumbnail-failure false)))

(defn- ^:async check-authentication-error
  [failure]
  (let [source  (uuid/next)
        library (uuid/next)
        cause   (error-of-type :authentication)
        lists   (atom 0)
        {:keys [store errors events finished?]} (opening-store source)]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (cond
                       (= command failure) (rx/observe-on :async (rx/throw cause))
                       (= command :get-file-libraries)
                       (if (= 1 (swap! lists inc))
                         (rx/of [{:id library}])
                         (rx/observe-on :async (rx/throw cause)))
                       (= command :get-file)
                       (if (= failure :refresh)
                         (rx/throw (error-of-type :not-found))
                         (rx/of {:id library :data {}}))
                       :else (rx/of {}))))}
         (ptk/emit! store (#'dw/fetch-libraries source #{}))
         (await (a/wait-for finished? "the authentication error reaches the store"))
         (t/is (= [cause] @errors))
         (t/is (not-any? #{::ntf/show ::dw/all-libraries-resolved} @events))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async inventory-authentication-errors-reach-the-global-handler
  (await (check-authentication-error :get-file-libraries)))

(t/deftest ^:async content-authentication-errors-reach-the-global-handler
  (await (check-authentication-error :get-file)))

(t/deftest ^:async thumbnail-authentication-errors-reach-the-global-handler
  (await (check-authentication-error :get-file-object-thumbnails)))

(t/deftest ^:async refresh-authentication-errors-reach-the-global-handler
  (await (check-authentication-error :refresh)))

(t/deftest ^:async finalizing-during-the-inventory-suppresses-the-late-error-and-opening-end
  (let [source    (uuid/next)
        inventory (rx/subject)
        {:keys [store errors events]} (opening-store source)]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [_ _] (rx/observe-on :async inventory)))}
         (ptk/emit! store (#'dw/fetch-libraries source #{}) (ptk/reify ::dw/finalize-workspace))
         (rx/error! inventory (error-of-type :network))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (empty? (observed-opening-steps events)))
         (t/is (not-any? #{::ntf/show} @events))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async late-failures-of-a-replaced-load-do-not-affect-the-current-library
  (let [source  (uuid/next)
        library (uuid/next)
        content (rx/subject)
        thumbs  (rx/subject)
        linked  (atom false)
        {:keys [store errors events finished?]} (opening-store source)]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (case command
                       :get-file-libraries (rx/of [{:id library :name "Assets"}])
                       :link-file-to-library (do (reset! linked true) (rx/of []))
                       :get-file (if @linked
                                   (rx/of {:id library :data {:name "New"}})
                                   (rx/observe-on :async content))
                       :get-file-object-thumbnails (if @linked (rx/of {}) (rx/observe-on :async thumbs)))))}
         (ptk/emit! store (#'dw/fetch-libraries source #{}) (dwl/link-file-to-library source library))
         (await (a/wait-for-store store #(= "New" (get-in @store [:files library :data :name]))
                                  "a replacement load installs the library"))
         (rx/error! content (error-of-type :network))
         (rx/error! thumbs (error-of-type :authentication))
         (await (a/wait-for finished? "the replaced opening load settles"))
         (t/is (empty? @errors))
         (t/is (not-any? #{::ntf/show} @events))
         (t/is (= "New" (get-in @store [:files library :data :name])))
         (t/is (= opening-steps (observed-opening-steps events)))))
      (finally
        (rx/dispose! store)))))

(defn- ^:async check-content-failure
  [scenario code]
  (let [source   (uuid/next)
        library  (uuid/next)
        fragment (uuid/next)
        entry    (cond-> {:id library :name "Assets" :is-indirect (= scenario :indirect)}
                   (= scenario :fragment) (assoc :deleted-at (js/Date.)))
        calls    (atom [])
        {:keys [store errors events]} (opening-store source)]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (swap! calls conj command)
                     (->> (case command
                            :link-file-to-library (rx/of [])
                            :get-file-libraries (rx/of [entry])
                            :get-file (if (= scenario :direct-fragment)
                                        (rx/of {:id library :data {:components (tr/->Pointer fragment {})}})
                                        (rp/handle-response {:status (if code 504 500)
                                                             :body {:type :server-error :code code}}))
                            :get-file-fragment (rx/throw (error-of-type :network))
                            :get-linked-library (rx/of {:id library :data {:components (tr/->Pointer fragment {})}})
                            :get-linked-library-fragment (rx/throw (error-of-type :not-found))
                            :get-file-object-thumbnails (rx/of {}))
                          (rx/observe-on :async))))}
         (ptk/emit! store (if (= scenario :link)
                            (dwl/link-file-to-library source library)
                            (#'dw/fetch-libraries source #{})))
         (await (a/wait-for-store store #(= :warning (get-in @store [:notification :level]))
                                  "the store handles the failed content read"))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (= (i18n/tr "workspace.libraries.load-failed" "Assets") (get-in @store [:notification :content])))
         (t/is (= 1 (count (filter #{::ntf/show} @events))))
         (t/is (not (contains? (:files @store) library)))
         (t/is (not-any? #{:unlink-file-from-library :update-file-v2 :update-file-library-sync-status} @calls))
         (if (= scenario :link)
           (t/is (some? (get-in @store [:workspace-library-link-confirmations library])))
           (t/is (some #{::dw/all-libraries-resolved} @events)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async a-network-failure-in-a-fragment-settles-with-one-content-warning
  (await (check-content-failure :direct-fragment nil)))

(t/deftest ^:async workspace-drops-a-deleted-library-when-its-fragment-loses-access
  (await (check-content-failure :fragment nil)))

(t/deftest ^:async a-statement-timeout-does-not-unlink-a-direct-library
  (await (check-content-failure :direct :statement-timeout)))

(t/deftest ^:async an-idle-transaction-timeout-does-not-unlink-a-direct-library
  (await (check-content-failure :direct :idle-in-transaction-timeout)))

(t/deftest ^:async an-indirect-library-read-failure-warns-without-unlinking
  (await (check-content-failure :indirect nil)))

(t/deftest ^:async a-read-failure-after-link-confirmation-does-not-undo-the-link
  (await (check-content-failure :link nil)))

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
       (t/is (= [[:get-file-libraries {:file-id source}]
                 [:get-file-libraries {:file-id source}]]
                (filterv #(= :get-file-libraries (first %)) @calls)))
       (t/is (= {:name "Latest" :pages-index {page {:id page :name "Latest page" :objects {}}}}
                (get-in @store [:files library :data])))
       (t/is (= {:is-indirect true :deleted-at marked :synced-at synced}
                (select-keys (get-in @store [:files library]) [:is-indirect :deleted-at :synced-at])))
       (t/is (nil? (get-in @store [:thumbnails :late])))))))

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

(t/deftest ^:async a-failed-inventory-refresh-settles-without-proving-the-route-is-gone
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
       (await (a/wait-for #(or (seq @errors) (some #{::dw/all-libraries-resolved} @events)) "the refresh settles"))
       (t/is (empty? @errors))
       (t/is (contains? (:files @store) library))
       (t/is (= 1 (count (filter #{::ntf/show} @events))))
       (t/is (= opening-steps (observed-opening-steps events)))
       (t/is (not (some #{:unlink-file-from-library} @calls)))
       (rx/dispose! store)))))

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
         (await (a/wait-for-store store #(nil? (get-in @store [:files detached]))
                                  "the inventory removes the unreachable dependency"))
         (t/is (= {:file-id source} @listing))
         (t/is (= #{source retained} (set (keys (:files @store)))))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async unlink-reloads-the-marked-library-when-a-direct-library-becomes-indirect
  (let [source  (uuid/next)
        library (uuid/next)
        load-id (uuid/next)
        marked  (js/Date.)
        data    {:components {} :pages-index {}}
        state   {:current-file-id source
                 :workspace-load-id load-id
                 :files {library {:id library
                                  :library-of source
                                  :library-link-id [load-id library]
                                  :is-indirect false
                                  :deleted-at marked
                                  :data {:components {}}}}}
        store   (ptk/store {:state state})]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _params]
                     (->> (case command
                            :unlink-file-from-library (rx/of nil)
                            :get-file-libraries (rx/of [{:id library :is-indirect true :deleted-at marked}])
                            :get-linked-library (rx/of {:id library :deleted-at marked :data data}))
                          (rx/observe-on :asap))))}
         (ptk/emit! store (dwl/unlink-file-from-library source library))
         (await (a/wait-for-store store #(some? (get-in @store [:files library :data]))
                                  "the remaining indirect route is loaded"))
         (let [file (get-in @store [:files library])]
           (t/is (= data (:data file)))
           (t/is (:is-indirect file))
           (t/is (not= [load-id library] (:library-link-id file))))))
      (finally
        (rx/dispose! store)))))

(defn- library-opening-fixture
  [changed?]
  (let [synced-at   (js/Date. 1000)
        modified-at (js/Date. 3000)
        library     (-> (cthf/sample-file :library :is-shared true)
                        (cths/add-sample-library-color :color :name "Color" :color "#ff0000")
                        (assoc :synced-at synced-at :modified-at modified-at))
        other       (cthf/sample-file :other-library :is-shared true)
        library-id  (:id library)
        other-id    (:id other)
        color-id    (first (keys (get-in library [:data :colors])))
        library     (assoc-in library [:data :colors color-id :modified-at] modified-at)
        fill        (cths/sample-fill-color :fill-color (if changed? "#000000" "#ff0000")
                                            :fill-color-ref-id color-id
                                            :fill-color-ref-file library-id)
        file        (-> (cthf/sample-file :file1)
                        (ctho/add-rect :rect :fills [fill]))
        inventory   [{:id library-id :is-indirect false
                      :modified-at modified-at :synced-at synced-at}
                     {:id other-id :is-indirect false
                      :modified-at modified-at :synced-at synced-at}]]
    {:file file
     :library-id library-id
     :other-id other-id
     :library-data (assoc (:data library) :name "Color library")
     :other-data (assoc (:data other) :name "Other library")
     :inventory inventory
     :modified-at modified-at
     :synced-at synced-at}))

(defn- consumer-state
  [{:keys [file]} & {:keys [can-edit] :or {can-edit true}}]
  {:permissions {:can-edit can-edit}
   :files {(:id file) {:id (:id file) :data (:data file)}}})

(defn- new-opening-event
  [load-id]
  (ptk/reify ::dw/initialize-workspace
    ptk/UpdateEvent
    (update [_ state]
      (assoc state :workspace-load-id load-id))))

(defn- ^:async check-library-reload
  [scenario]
  (let [source    (uuid/next)
        library   (uuid/next)
        load-id   (uuid/next)
        marked    (js/Date. 1)
        synced    (js/Date. 2)
        data      {:name "Local edits"}
        known     {:id library :name "Assets" :library-of source :library-link-id [load-id library]
                   :is-indirect false :data data :revn 3 :vern 1}
        response  (rx/subject)
        lists     (atom 0)
        calls     (atom [])
        {:keys [store errors events]} (opening-store source {:workspace-load-id load-id :files {library known}})]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (swap! calls conj command)
                     (case command
                       :link-file-to-library (rx/of [])
                       :get-file-libraries (rx/of (if (= 1 (swap! lists inc))
                                                    [{:id library :name "Assets" :is-indirect false}]
                                                    []))
                       :get-file-object-thumbnails (rx/of {})
                       :get-file (rx/observe-on :async (rx/take 1 response)))))}
         (ptk/emit! store (dwl/link-file-to-library source library))
         (await (a/wait-for #(some #{:get-file} @calls) "the link starts a fresh read"))
         (ptk/emit! store #(assoc-in % [:files library :synced-at] synced))
         (case scenario
           :same-version
           (do (rx/push! response {:id library :revn 3 :vern 1 :deleted-at marked :data {:name "Server"}})
               (await (a/wait-for-store store #(= marked (get-in @store [:files library :deleted-at]))
                                        "the file updates only the unchanged metadata")))
           :failure
           (do (rx/error! response (error-of-type :server-error))
               (await (a/wait-for-store store #(= :warning (get-in @store [:notification :level]))
                                        "the reload warns without discarding local edits")))
           :absent
           (do (rx/error! response (error-of-type :not-found))
               (await (a/wait-for-store store #(nil? (get-in @store [:files library]))
                                        "a current inventory confirms the route is gone"))))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (not-any? #{:unlink-file-from-library} @calls))
         (t/is (= (if (= scenario :failure) 1 0) (count (filter #{::ntf/show} @events))))
         (when-not (= scenario :absent)
           (t/is (= [synced data] ((juxt :synced-at :data) (get-in @store [:files library])))))))
      (finally
        (rx/dispose! store)))))

(defn- ^:async check-failed-refresh-read
  [scenario]
  (let [source   (uuid/next)
        id       (uuid/next)
        load-id  (uuid/next)
        data     {:name "Local edits"}
        known    {:id id :library-of source :library-link-id [load-id id]
                  :data data :vern 1 :revn 3 :is-indirect false}
        mark     (js/Date. 1)
        sync     (js/Date. 2)
        later    (js/Date. 3)
        entry    {:id id :deleted-at mark :is-indirect true :synced-at sync}
        response (rx/subject)
        calls    (atom [])
        target   (if (= scenario :fragment) :get-linked-library-fragment :get-linked-library)
        {:keys [store errors events finished?]}
        (opening-store source {:workspace-load-id load-id :files {id known} :permissions {:can-edit true}})]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [cmd _]
                     (swap! calls conj cmd)
                     (cond
                       (= cmd target) (rx/observe-on :async (rx/take 1 response))
                       (= @calls [:get-file-libraries]) (rx/of [{:id id :is-indirect false}])
                       (= cmd :get-file-libraries) (if (= scenario :inventory)
                                                     (rx/observe-on :async (rx/take 1 response))
                                                     (rx/of [entry]))
                       (= cmd :get-file) (rx/throw (error-of-type :not-found))
                       (= cmd :get-linked-library)
                       (rx/of {:id id :data {:components (tr/->Pointer (uuid/next) {})}})
                       :else (rx/of {}))))}
         (ptk/emit! store (#'dw/fetch-libraries source #{}))
         (if (= scenario :inventory)
           (do
             (await (a/wait-for #(= 2 (count (filter #{:get-file-libraries} @calls))) "the refresh starts"))
             (ptk/emit! store #(assoc-in % [:files id :deleted-at] later))
             (rx/error! response (error-of-type :server-error)))
           (await (a/wait-for #(some #{target} @calls) "the scoped read starts")))
         (when-not (= scenario :inventory)
           (case scenario
             :fragment (ptk/emit! store #(assoc-in % [:files id :synced-at] later))
             :mark (ptk/emit! store #(assoc-in % [:files id :deleted-at] later))
             :restore (ptk/emit! store (dwl/cleanup-unlinked-libraries
                                        source load-id {id (get-in @store [:files id :library-link-id])}
                                        {} [{:id id :is-indirect false}]
                                        {:order 1}))
             nil)
           (if (= scenario :success)
             (rx/push! response {:id id :revn 3 :vern 1 :deleted-at nil :data {:name "Server"}})
             (rx/error! response (error-of-type :not-found))))
         (await (a/wait-for finished? "the failed read settles"))
         (let [file (get-in @store [:files id])
               live (contains? #{:restore :success} scenario)]
           (t/is (empty? @errors))
           (t/is (= 2 (count (filter #{:get-file-libraries} @calls))))
           (t/is (identical? data (:data file)))
           (t/is (= (cond (= scenario :restore) [nil false nil]
                          (= scenario :success) [nil true sync]
                          (= scenario :inventory) [later false nil]
                          (= scenario :fragment) [mark true later]
                          (= scenario :mark) [later true sync]
                          :else [mark true sync])
                    ((juxt :deleted-at :is-indirect :synced-at) file)))
           (t/is (= live (dwl/accessible-main-file? @store id)))
           (t/is (= live (some? (#'dch/get-undo-base @store {:file-id id :file-vern 1}))))
           (t/is (not-any? #{:unlink-file-from-library :update-file-v2} @calls))
           (t/is (not-any? #{::dch/commit-changes ::dps/force-persist} @events)))))
      (finally (rx/dispose! store)))))

(t/deftest ^:async refreshed-mark-survives-a-failed-scoped-read
  (await (check-failed-refresh-read :file)))

(t/deftest ^:async refreshed-mark-survives-a-failed-fragment-with-a-newer-sync-date
  (await (check-failed-refresh-read :fragment)))

(t/deftest ^:async a-newer-mark-preserves-other-refreshed-fields
  (await (check-failed-refresh-read :mark)))

(t/deftest ^:async a-later-restoration-supersedes-a-failed-scoped-read
  (await (check-failed-refresh-read :restore)))

(t/deftest ^:async a-failed-inventory-does-not-supply-metadata
  (await (check-failed-refresh-read :inventory)))

(t/deftest ^:async a-covering-read-supplies-the-mark-instead-of-the-refresh
  (await (check-failed-refresh-read :success)))

(t/deftest ^:async a-same-revision-initial-read-merges-metadata-without-replacing-edits
  (await (check-library-reload :same-version)))

(t/deftest ^:async a-failed-reload-keeps-the-installed-library-and-local-edits
  (await (check-library-reload :failure)))

(t/deftest ^:async a-current-inventory-can-retire-a-previously-loaded-library
  (await (check-library-reload :absent)))

(defn- ^:async check-inventory-during-content-read
  [scenario]
  (let [source    (uuid/next)
        library   (uuid/next)
        removed   (uuid/next)
        marked    (js/Date. 1)
        restored? (= scenario :unmark)
        restore?  (contains? #{:restore :remark} scenario)
        covering  (rx/subject)
        new-mark  (js/Date. 3)
        sync-date (js/Date. 2)
        initial   {:id library :name "Assets" :is-indirect false :deleted-at (when restored? marked)}
        refreshed (assoc initial :deleted-at (when-not restored? marked) :is-indirect true)
        content   (rx/subject)
        fragment  (uuid/next)
        unlinks   (atom [])
        scoped    (atom [])
        {:keys [store errors events finished?]} (opening-store source)]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (rx/of (if (seq @unlinks) [refreshed] [initial {:id removed}]))
                       :unlink-file-from-library (do (swap! unlinks conj (:library-id params)) (rx/of nil))
                       :get-file-object-thumbnails (rx/of {})
                       :get-file (if (= removed (:id params))
                                   (rx/of {:id removed :data {}})
                                   (rx/observe-on :async (rx/take 1 content)))
                       :get-linked-library (if restored?
                                             (rx/observe-on :async (rx/take 1 content))
                                             (do (swap! scoped conj params)
                                                 (if restore?
                                                   (rx/observe-on :async (rx/take 1 covering))
                                                   (rx/of {:id library :revn 5 :vern 1 :data {}}))))
                       :get-linked-library-fragment (do (swap! scoped conj params)
                                                        (rx/of {:data {}})))))}
         (ptk/emit! store (#'dw/fetch-libraries source #{})
                    (dwl/unlink-file-from-library source removed))
         (await (a/wait-for-store store #(true? (get-in @store [:files library :is-indirect]))
                                  "unlinking the other library refreshes this route"))
         (ptk/emit! store #(assoc-in % [:files library :synced-at] sync-date))
         (when restore?
           (ptk/emit! store (dps/reconcile-restored-library {:file-id library :revn 5 :vern 1})))
         (if (= scenario :failure)
           (rx/error! content (error-of-type :server-error))
           (rx/push! content {:id library :revn 2 :vern 0 :deleted-at (:deleted-at initial) :data {:name "Valid"}}))
         (await (a/wait-for finished? "the opening read settles"))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (= [removed] @unlinks))
         (case scenario
           :failure
           (do (t/is (nil? (get-in @store [:files library])))
               (t/is (= 1 (count (filter #{::ntf/show} @events))))
               (ptk/emit! store (new-opening-event (uuid/next)) (#'dw/fetch-libraries source #{}))
               (await (a/wait-for-store store #(= 5 (get-in @store [:files library :revn]))
                                        "reopening reads the still-linked library")))

           (:restore :remark)
           (do (await (a/wait-for #(seq @scoped) "the restore starts a scoped GET"))
               (when (= scenario :remark)
                 (ptk/emit! store #(assoc-in % [:files library :deleted-at] new-mark)))
               (rx/push! covering {:id library :revn 5 :vern 1 :deleted-at nil
                                   :data {:components (tr/->Pointer fragment {})}})
               (await (a/wait-for-store store #(= 5 (get-in @store [:files library :revn]))
                                        "the scoped read covers the restore minimum"))
               (t/is (= [[source library nil] [source library fragment]]
                        (mapv (juxt :file-id :library-id :fragment-id) @scoped)))
               (t/is (= (when (= scenario :remark) new-mark) (get-in @store [:files library :deleted-at])))
               (t/is (= sync-date (get-in @store [:files library :synced-at]))))

           (t/is (= [true sync-date (:deleted-at refreshed) {:name "Valid" :pages-index {}}]
                    ((juxt :is-indirect :synced-at :deleted-at :data) (get-in @store [:files library])))))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async a-direct-read-keeps-a-newer-mark-and-local-sync-date
  (await (check-inventory-during-content-read :mark)))

(t/deftest ^:async a-scoped-read-keeps-a-newer-unmark-and-local-sync-date
  (await (check-inventory-during-content-read :unmark)))

(t/deftest ^:async a-failed-direct-read-after-a-mark-does-not-unlink-and-reopening-recovers
  (await (check-inventory-during-content-read :failure)))

(t/deftest ^:async a-mark-during-a-direct-read-scopes-the-pending-restore-and-fragments
  (await (check-inventory-during-content-read :restore)))

(t/deftest ^:async a-covering-restore-read-keeps-a-mark-changed-during-that-read
  (await (check-inventory-during-content-read :remark)))

(t/deftest ^:async a-shared-refresh-cannot-remove-a-later-confirmed-dependency
  (let [source    (uuid/next)
        first-id  (uuid/next)
        library   (uuid/next)
        removed   (uuid/next)
        inventory (rx/subject)
        first-rpc (rx/subject)
        other-rpc (rx/subject)
        lists     (atom 0)
        {:keys [store errors finished?]} (opening-store source)]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (case (swap! lists inc)
                                             1 (rx/of [{:id first-id} {:id library} {:id removed}])
                                             2 (rx/observe-on :async (rx/take 1 inventory))
                                             3 (rx/of [{:id first-id} {:id library :is-indirect true}]))
                       :unlink-file-from-library (rx/of nil)
                       :get-file (if (= removed (:id params))
                                   (rx/of {:id removed :data {}})
                                   (rx/observe-on :async (if (= first-id (:id params)) first-rpc other-rpc)))
                       :get-file-object-thumbnails (rx/of {}))))}
         (ptk/emit! store (#'dw/fetch-libraries source #{}))
         (rx/error! first-rpc (error-of-type :not-found))
         (await (a/wait-for #(= 2 @lists) "the first miss starts the shared inventory"))
         (let [link (get-in @store [:files library :library-link-id])]
           (ptk/emit! store (dwl/unlink-file-from-library source removed))
           (await (a/wait-for-store store #(true? (get-in @store [:files library :is-indirect]))
                                    "a newer inventory confirms the same link"))
           (rx/error! other-rpc (error-of-type :not-found))
           (await (a/settle))
           (rx/push! inventory [])
           (await (a/wait-for finished? "both reads settle"))
           (t/is (empty? @errors))
           (t/is (= 3 @lists))
           (t/is (= link (get-in @store [:files library :library-link-id]))))))
      (finally
        (rx/dispose! store)))))

(defn- start-library-opening
  [store source]
  (ptk/emit! store (#'dw/fetch-libraries source #{})))

(t/deftest ^:async opening-checks-updates-after-all-libraries-load
  (let [fixture     (library-opening-fixture true)
        {:keys [file library-id other-id library-data other-data inventory]} fixture
        source      (:id file)
        other-read  (rx/subject)
        color-read  (rx/subject)
        delay-gate  (rx/subject)
        delay-count (atom 0)
        calls       (atom [])
        delay       rx/delay
        timer       rx/timer
        {:keys [store errors events]} (opening-store source (consumer-state fixture))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        (do (swap! delay-count inc)
                            (->> source-stream
                                 (rx/mapcat (fn [event]
                                              (rx/concat (rx/ignore (rx/take 1 delay-gate))
                                                         (rx/of event))))))
                        (delay ms source-stream))))
          rx/timer (mock/stub
                    (fn [& args]
                      (if (= [0] (vec args))
                        (rx/of 0)
                        (apply timer args))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (swap! calls conj [command params])
                     (->> (case command
                            :get-file-libraries (rx/of inventory)
                            :get-file (cond
                                        (= other-id (:id params)) (rx/take 1 other-read)
                                        (= library-id (:id params)) (rx/take 1 color-read)
                                        :else (rx/throw (ex-info "Unexpected file" {:params params})))
                            :get-file-object-thumbnails (rx/of {})
                            (rx/throw (ex-info "Unexpected RPC" {:command command})))
                          (rx/observe-on :async))))}
         (start-library-opening store source)
         (await (a/wait-for
                 #(= 2 (count (filter (fn [[command params]]
                                        (and (= :get-file command)
                                             (contains? #{library-id other-id} (:id params))))
                                      @calls)))
                 "both library loads start"))
         (t/is (nil? (:notification @store)))
         (rx/push! other-read {:id other-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data other-data})
         (await (a/wait-for-store store #(= "Other library" (get-in @store [:files other-id :data :name]))
                                  "the other library finishes first"))
         (await (a/settle))
         (t/is (not (some #{::dw/check-libraries-synchronization ::dw/all-libraries-resolved} @events)))
         (t/is (zero? @delay-count) "the check delay has not started")
         (rx/push! color-read {:id library-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data library-data})
         (await (a/wait-for-store store #(= "Color library" (get-in @store [:files library-id :data :name]))
                                  "the color library data is installed"))
         (await (a/wait-for #(some #{::dw/all-libraries-resolved} @events)
                            "the opening resolves"))
         (await (a/settle))
         (t/is (= [::dw/check-libraries-synchronization ::dw/all-libraries-resolved]
                  (filterv #{::dw/check-libraries-synchronization ::dw/all-libraries-resolved}
                           @events)))
         (t/is (= 1 @delay-count))
         (t/is (nil? (:notification @store)) "the delayed check has not run yet")
         (rx/push! delay-gate :go)
         (await (a/wait-for-store store #(= :sync-dialog (get-in @store [:notification :tag]))
                                  "the sync dialog appears"))
         (await (a/settle))
         (t/is (= 1 (count (filter #{::ntf/show} @events))))
         (t/is (= 1 (count (filter #{::dwl/notify-sync-file} @events))))
         (t/is (empty? @errors))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async empty-inventory-releases-the-opening-end-once
  (let [fixture     (library-opening-fixture false)
        source      (:id (:file fixture))
        delay-count (atom 0)
        delay       rx/delay
        {:keys [store errors events]} (opening-store source (consumer-state fixture))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        (do (swap! delay-count inc) (rx/empty))
                        (delay ms source-stream))))
          rp/cmd! (mock/stub
                   (fn [command _]
                     (case command
                       :get-file-libraries (rx/of [])
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (start-library-opening store source)
         (await (a/wait-for #(some #{::dw/all-libraries-resolved} @events)
                            "the opening finishes"))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (zero? @delay-count))
         (t/is (= opening-steps (observed-opening-steps events)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async a-local-library-drop-still-releases-the-opening-end-once
  (let [fixture      (library-opening-fixture false)
        source       (:id (:file fixture))
        valid-id     (:other-id fixture)
        broken-id    (:library-id fixture)
        valid-data   (:other-data fixture)
        marked       (js/Date. 1000)
        inventory    [{:id valid-id :is-indirect false
                       :modified-at marked :synced-at marked}
                      {:id broken-id :is-indirect false :deleted-at marked
                       :modified-at marked :synced-at marked}]
        delay-count  (atom 0)
        delay        rx/delay
        {:keys [store errors events]} (opening-store source (consumer-state fixture))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        (do (swap! delay-count inc) (rx/empty))
                        (delay ms source-stream))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (rx/of inventory)
                       :get-file (rx/of {:id valid-id :revn 1 :vern 0 :modified-at marked :data valid-data})
                       :get-linked-library (rx/throw (error-of-type :not-found))
                       :get-file-object-thumbnails (rx/of {})
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (start-library-opening store source)
         (await (a/wait-for-store
                 store
                 #(and (= "Other library" (get-in @store [:files valid-id :data :name]))
                       (not (contains? (:files @store) broken-id))
                       (some #{::dw/all-libraries-resolved} @events))
                 "the valid library loads and the broken one drops locally"))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (zero? @delay-count))
         (t/is (= 1 (count (filter #{::dw/check-libraries-synchronization} @events))))
         (t/is (= 1 (count (filter #{::dw/all-libraries-resolved} @events))))
         (t/is (= 1 (count (filter #{::ntf/show} @events))))
         (t/is (= :warning (get-in @store [:notification :level])))
         (t/is (not= :sync-dialog (get-in @store [:notification :tag])))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async opening-skips-the-consumer-unloaded-entries-and-other-files-dependencies
  (let [source  (uuid/next)
        load-id (uuid/next)
        pending (uuid/next)
        foreign (uuid/next)
        stale   (uuid/next)
        recent  {:library-of source :library-link-id [load-id (uuid/next)]
                 :modified-at (js/Date. 3000) :synced-at (js/Date. 1000)}
        files   {source  (assoc recent :id source :data {})
                 pending (assoc recent :id pending)
                 stale   (assoc recent :id stale :data {} :library-link-id [(uuid/next) (uuid/next)])
                 foreign (assoc recent :id foreign :data {} :library-of (uuid/next))}
        delay   rx/delay
        {:keys [store errors events]} (opening-store source {:files files :workspace-load-id load-id})]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub (fn [ms stream] (if (= ms 1000) stream (delay ms stream))))}
         (ptk/emit! store (#'dw/check-libraries-synchronization source load-id))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (= [::dw/check-libraries-synchronization] @events))))
      (finally
        (rx/dispose! store)))))

(defn- ^:async open-after-direct-miss
  [fixture & {:keys [omit-color omit-other ignore-until close]}]
  (let [{:keys [file library-id library-data inventory synced-at modified-at]} fixture
        source    (:id file)
        initial   (cond-> [(assoc (first inventory) :modified-at (if omit-color modified-at synced-at))]
                    omit-other (conj (assoc (second inventory) :modified-at synced-at)))
        refreshed (if omit-color [] [(assoc (first inventory) :deleted-at modified-at)])
        state     (assoc-in (consumer-state fixture) [:files source :ignore-sync-until] ignore-until)
        lists     (atom 0)
        reads     (atom [])
        gate      (rx/subject)
        delays    (atom 0)
        delay     rx/delay
        timer     rx/timer
        {:keys [store errors events finished?]} (opening-store source state)]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        (do (swap! delays inc)
                            (rx/concat (rx/ignore (rx/take 1 gate)) source-stream))
                        (delay ms source-stream))))
          rx/timer (mock/stub
                    (fn [& args]
                      (if (= [0] (vec args)) (rx/of 0) (apply timer args))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (->> (case command
                            :get-file-libraries (rx/of (if (= 1 (swap! lists inc)) initial refreshed))
                            :get-file (rx/throw (error-of-type :not-found))
                            :get-linked-library
                            (do (swap! reads conj [(:file-id params) (:library-id params)])
                                (rx/of {:id library-id :revn 2 :vern 0 :deleted-at modified-at
                                        :modified-at modified-at :data library-data}))
                            (rx/throw (ex-info "Unexpected RPC" {:command command})))
                          (rx/observe-on :async))))}
         (start-library-opening store source)
         (await (a/wait-for finished? "the refreshed inventory and scoped read settle"))
         (t/is (empty? @errors))
         (t/is (= opening-steps (observed-opening-steps events)))
         (t/is (= 2 @lists))
         (t/is (= (if omit-color [] [[source library-id]]) @reads))
         (when omit-other
           (t/is (not (contains? (:files @store) (:other-id fixture)))))
         (if omit-color
           (t/is (not (contains? (:files @store) library-id)))
           (let [library (get-in @store [:files library-id])]
             (t/is (= modified-at (:modified-at library) (:deleted-at library)))
             (t/is (= library-data (:data library)))))
         (t/is (not (some #{::dwl/notify-sync-file} @events)))
         (when close
           (ptk/emit! store (ptk/reify ::dw/finalize-workspace)))
         (rx/push! gate :go)
         (await (a/settle))
         {:delays @delays
          :checks (count (filter #{::dwl/notify-sync-file} @events))
          :dialog (= :sync-dialog (get-in @store [:notification :tag]))}))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async opening-offers-the-color-installed-after-the-library-was-marked
  (let [result (await (open-after-direct-miss (library-opening-fixture true)))]
    (t/is (= {:delays 1 :checks 1 :dialog true} result))))

(t/deftest ^:async opening-checks-but-does-not-offer-a-matching-recovered-color
  (let [result (await (open-after-direct-miss (library-opening-fixture false)))]
    (t/is (= {:delays 1 :checks 1 :dialog false} result))))

(t/deftest ^:async opening-skips-a-newer-library-omitted-by-the-refresh
  (let [result (await (open-after-direct-miss (library-opening-fixture true) :omit-color true))]
    (t/is (= {:delays 0 :checks 0 :dialog false} result))))

(t/deftest ^:async opening-offers-the-recovered-dependency-when-another-is-omitted
  (let [result (await (open-after-direct-miss (library-opening-fixture true) :omit-other true))]
    (t/is (= {:delays 1 :checks 1 :dialog true} result))))

(t/deftest ^:async opening-respects-ignore-until-for-the-recovered-library
  (let [result (await (open-after-direct-miss (library-opening-fixture true) :ignore-until (js/Date. 4000)))]
    (t/is (= {:delays 0 :checks 0 :dialog false} result))))

(t/deftest ^:async closing-during-the-recovered-library-delay-cancels-the-check
  (let [result (await (open-after-direct-miss (library-opening-fixture true) :close true))]
    (t/is (= {:delays 1 :checks 0 :dialog false} result))))

(t/deftest ^:async opening-without-effective-changes-shows-no-dialog
  (let [fixture (library-opening-fixture false)
        {:keys [file library-id other-id library-data other-data inventory]} fixture
        source  (:id file)
        timer   rx/timer
        delay   rx/delay
        {:keys [store errors events]} (opening-store source (consumer-state fixture))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        source-stream
                        (delay ms source-stream))))
          rx/timer (mock/stub
                    (fn [& args]
                      (if (= [0] (vec args))
                        (rx/of 0)
                        (apply timer args))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (rx/of inventory)
                       :get-file (cond
                                   (= library-id (:id params))
                                   (rx/of {:id library-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data library-data})
                                   (= other-id (:id params))
                                   (rx/of {:id other-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data other-data})
                                   :else (rx/throw (ex-info "Unexpected file" {:params params})))
                       :get-file-object-thumbnails (rx/of {})
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (start-library-opening store source)
         (await (a/wait-for #(some #{::dw/all-libraries-resolved} @events)
                            "the opening finishes"))
         (await (a/wait-for #(some #{::dwl/notify-sync-file} @events)
                            "the opening checks for updates"))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (nil? (:notification @store)))
         (t/is (not (some #{::ntf/show} @events)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async opening-without-edit-permission-shows-no-dialog
  (let [fixture (library-opening-fixture true)
        {:keys [file library-id other-id library-data other-data inventory]} fixture
        source  (:id file)
        timer   rx/timer
        delay   rx/delay
        {:keys [store errors events]} (opening-store source (consumer-state fixture :can-edit false))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        source-stream
                        (delay ms source-stream))))
          rx/timer (mock/stub
                    (fn [& args]
                      (if (= [0] (vec args))
                        (rx/of 0)
                        (apply timer args))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (rx/of inventory)
                       :get-file (cond
                                   (= library-id (:id params))
                                   (rx/of {:id library-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data library-data})
                                   (= other-id (:id params))
                                   (rx/of {:id other-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data other-data})
                                   :else (rx/throw (ex-info "Unexpected file" {:params params})))
                       :get-file-object-thumbnails (rx/of {})
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (start-library-opening store source)
         (await (a/wait-for #(some #{::dw/all-libraries-resolved} @events)
                            "the opening finishes"))
         (await (a/wait-for #(some #{::dwl/notify-sync-file} @events)
                            "the opening checks for updates"))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (nil? (:notification @store)))
         (t/is (not (some #{::ntf/show} @events)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async opening-cancelled-during-a-load-never-releases-the-old-end
  (let [fixture    (library-opening-fixture true)
        {:keys [file library-id other-id library-data other-data inventory]} fixture
        source     (:id file)
        color-read (rx/subject)
        calls      (atom [])
        delay      rx/delay
        {:keys [store errors events]} (opening-store source (consumer-state fixture))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        (rx/empty)
                        (delay ms source-stream))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (swap! calls conj [command params])
                     (->> (case command
                            :get-file-libraries (rx/of inventory)
                            :get-file (if (= library-id (:id params))
                                        color-read
                                        (rx/of {:id other-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data other-data}))
                            :get-file-object-thumbnails (rx/of {})
                            (rx/throw (ex-info "Unexpected RPC" {:command command})))
                          (rx/observe-on :async))))}
         (start-library-opening store source)
         (await (a/wait-for #(= 2 (count (filter (comp #{:get-file} first) @calls)))
                            "the loads start"))
         (ptk/emit! store (new-opening-event (uuid/next)))
         (rx/push! color-read {:id library-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data library-data})
         (await (a/settle))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (not (some #{::dw/check-libraries-synchronization ::dw/all-libraries-resolved} @events)))
         (t/is (not= "Color library" (get-in @store [:files library-id :data :name])))
         (t/is (not (some #{::ntf/show} @events)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async opening-cancelled-during-the-delay-shows-no-dialog
  (let [fixture     (library-opening-fixture true)
        {:keys [file library-id other-id library-data other-data inventory]} fixture
        source      (:id file)
        delay-gate  (rx/subject)
        delay-count (atom 0)
        delay       rx/delay
        timer       rx/timer
        {:keys [store errors events]} (opening-store source (consumer-state fixture))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        (do (swap! delay-count inc)
                            (->> source-stream
                                 (rx/mapcat (fn [event]
                                              (rx/concat (rx/ignore (rx/take 1 delay-gate))
                                                         (rx/of event))))))
                        (delay ms source-stream))))
          rx/timer (mock/stub
                    (fn [& args]
                      (if (= [0] (vec args))
                        (rx/of 0)
                        (apply timer args))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (rx/of inventory)
                       :get-file (cond
                                   (= library-id (:id params))
                                   (rx/of {:id library-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data library-data})
                                   (= other-id (:id params))
                                   (rx/of {:id other-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data other-data})
                                   :else (rx/throw (ex-info "Unexpected file" {:params params})))
                       :get-file-object-thumbnails (rx/of {})
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (start-library-opening store source)
         (await (a/wait-for #(some #{::dw/check-libraries-synchronization} @events)
                            "the check starts its delay"))
         (await (a/wait-for #(some #{::dw/all-libraries-resolved} @events)
                            "the opening releases its end"))
         (t/is (= 1 @delay-count))
         (ptk/emit! store (new-opening-event (uuid/next)))
         (rx/push! delay-gate :go)
         (await (a/settle))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (not (some #{::dwl/notify-sync-file} @events)))
         (t/is (nil? (:notification @store)))
         (t/is (not (some #{::ntf/show} @events)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async opening-cancelled-while-timer-pending-shows-no-dialog
  (let [fixture     (library-opening-fixture true)
        {:keys [file library-id other-id library-data other-data inventory]} fixture
        source      (:id file)
        timer-gate  (rx/subject)
        timer-count (atom 0)
        delay       rx/delay
        timer       rx/timer
        {:keys [store errors events]} (opening-store source (consumer-state fixture))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        source-stream
                        (delay ms source-stream))))
          rx/timer (mock/stub
                    (fn [& args]
                      (if (= [0] (vec args))
                        (do (swap! timer-count inc)
                            (rx/concat (rx/ignore (rx/take 1 timer-gate))
                                       (rx/of 0)))
                        (apply timer args))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (rx/of inventory)
                       :get-file (cond
                                   (= library-id (:id params))
                                   (rx/of {:id library-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data library-data})
                                   (= other-id (:id params))
                                   (rx/of {:id other-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data other-data})
                                   :else (rx/throw (ex-info "Unexpected file" {:params params})))
                       :get-file-object-thumbnails (rx/of {})
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (start-library-opening store source)
         (await (a/wait-for #(some #{::dwl/notify-sync-file} @events)
                            "the update check starts its timer"))
         (t/is (= 1 @timer-count))
         (t/is (nil? (:notification @store)))
         (ptk/emit! store (new-opening-event (uuid/next)))
         (rx/push! timer-gate :go)
         (await (a/settle))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (nil? (:notification @store)))
         (t/is (not (some #{::ntf/show} @events)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async late-old-opening-response-leaves-only-the-new-notice
  (let [fixture     (library-opening-fixture true)
        {:keys [file library-id library-data]} fixture
        source      (:id file)
        old-read    (rx/subject)
        reads       (atom 0)
        delay       rx/delay
        timer       rx/timer
        {:keys [store errors events]} (opening-store source (consumer-state fixture))]
    (try
      (await
       (mock/with-mocks*
         {rx/delay (mock/stub
                    (fn [ms source-stream]
                      (if (= ms 1000)
                        source-stream
                        (delay ms source-stream))))
          rx/timer (mock/stub
                    (fn [& args]
                      (if (= [0] (vec args))
                        (rx/of 0)
                        (apply timer args))))
          rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-libraries (rx/of [{:id library-id :is-indirect false
                                                    :modified-at (:modified-at fixture)
                                                    :synced-at (:synced-at fixture)}])
                       :get-file (if (= 1 (swap! reads inc))
                                   old-read
                                   (rx/of {:id library-id :revn 1 :vern 0 :modified-at (js/Date. 3000) :data library-data}))
                       :get-file-object-thumbnails (rx/of {})
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (start-library-opening store source)
         (await (a/wait-for #(= 1 @reads) "the old opening requests the library"))
         (ptk/emit! store (new-opening-event (uuid/next)))
         (start-library-opening store source)
         (await (a/wait-for #(= 2 @reads) "the new opening requests the library"))
         (rx/push! old-read {:id library-id :revn 1 :vern 0
                             :modified-at (js/Date. 3000)
                             :data (assoc library-data :name "Old library")})
         (await (a/wait-for-store store #(= "Color library" (get-in @store [:files library-id :data :name]))
                                  "the new opening installs its data"))
         (await (a/wait-for #(some #{::dw/all-libraries-resolved} @events)
                            "the new opening resolves"))
         (await (a/settle))
         (t/is (empty? @errors))
         (t/is (= "Color library" (get-in @store [:files library-id :data :name])))
         (t/is (= 1 (count (filter #{::dw/all-libraries-resolved} @events))))
         (t/is (= 1 (count (filter #{::dwl/notify-sync-file} @events))))
         (t/is (= 1 (count (filter #{::ntf/show} @events))))
         (t/is (= :sync-dialog (get-in @store [:notification :tag])))))
      (finally
        (rx/dispose! store)))))
