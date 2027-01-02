;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.logic.tokens-source-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.files.tokens :as cfo]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.tokens :as ctht]
   [app.common.time :as ct]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.notifications :as dwntf]
   [app.main.data.workspace.pages :as-alias dwpg]
   [app.main.data.workspace.tokens.application :as dwta]
   [app.main.data.workspace.tokens.correction :as dwtc]
   [app.main.data.workspace.tokens.library-edit :as dwtl]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.data.workspace.undo :as dwu]
   [app.main.repo :as rp]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.pages :as thp]
   [frontend-tests.helpers.persistence :as thps]
   [frontend-tests.helpers.state :as ths]
   [frontend-tests.helpers.wasm :as thw]
   [frontend-tests.tokens.helpers.state :as tohs]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each
  {:before (fn []
             (thp/reset-idmap!)
             (thw/setup-wasm-mocks!))
   :after  thw/teardown-wasm-mocks!})

(defn- setup-library
  "A library whose active set defines `red` as green."
  []
  (ctht/sample-file-with-tokens
   :file-id :library
   :lib-fn #(-> %
                (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :library-set)
                                                   :name "library-set"))
                (ctob/add-token (cthi/id :library-set)
                                (ctob/make-token :id (cthi/new-id! :library-red)
                                                 :name "red"
                                                 :type :color
                                                 :value "#00ff00")))
   :status-fn #(ctos/set-tokens-status % #{} #{(cthi/id :library-set)})))

(defn- setup-file
  "A file whose own active set defines `red` as dark red, applied to the
  fill of a rectangle."
  []
  (-> (ctht/sample-file-with-tokens
       :file-id :local
       :lib-fn #(-> %
                    (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :local-set)
                                                       :name "local-set"))
                    (ctob/add-token (cthi/id :local-set)
                                    (ctob/make-token :id (cthi/new-id! :local-red)
                                                     :name "red"
                                                     :type :color
                                                     :value "rgb(123, 34, 34)")))
       :status-fn #(ctos/set-tokens-status % #{} #{(cthi/id :local-set)}))
      (ctho/add-rect :rect1)
      (ctht/apply-token-to-shape :rect1 "red" [:fill] [:fill] "#7b2222")))

(defn- fill-color
  [store]
  (let [file (ths/get-file-from-state @store)]
    (-> (cths/get-shape file :rect1) :fills first :fill-color)))

(defn- active-set-ids
  [store]
  (-> (ths/get-file-from-state @store) ctht/get-tokens-status ctos/get-active-set-ids))

(defn- tokens-source
  [store]
  (-> (ths/get-file-from-state @store) ctht/get-tokens-source))

(defn- ^:async use-library-tokens
  "Set `library` as tokens source and wait for the canvas to use it."
  [store library]
  (ptk/emit! store (dwtl/set-tokens-source (:id library)))
  (await (async/wait-for-store store #(= "#00ff00" (fill-color store))
                               "the fill uses the library value of `red`")))

(t/deftest ^:async switching-tokens-source-updates-the-canvas
  (let [library (setup-library)
        file    (setup-file)
        store   (ths/setup-store file {:libraries [library]})]

    (t/is (= "#7b2222" (fill-color store)))

    (ptk/emit! store (dwtl/set-tokens-source (:id library)))
    (await (async/wait-for-store store #(= "#00ff00" (fill-color store))
                                 "the fill uses the library value of `red`"))
    (t/is (= "#00ff00" (fill-color store))
          "Setting the library as tokens source resolves `red` from the library")

    (ptk/emit! store (dwtl/set-tokens-source (:id file)))
    ;; The change goes through the propagation, after the tokens resolve
    (await (async/wait-for-store store #(contains? (active-set-ids store) (cthi/id :local-set))
                                 "the local set is active again"))
    (t/is (contains? (active-set-ids store) (cthi/id :local-set))
          "Going back to the local tokens keeps the local set active")
    (await (async/wait-for-store store #(= "#7b2222" (fill-color store))
                                 "the fill uses the local value of `red` again"))
    (t/is (= "#7b2222" (fill-color store))
          "Going back to the local tokens resolves `red` from the file again")

    (rx/dispose! store)))

(t/deftest ^:async undoing-a-tokens-source-switch-restores-the-source-and-the-canvas
  (let [library (setup-library)
        file    (setup-file)
        store   (ths/setup-store file {:libraries [library]})
        source  (tokens-source store)]
    (ptk/emit! store (tohs/watch-undo-stack))
    (await (use-library-tokens store library))
    (await (async/wait-for-store store #(empty? (get-in @store [:workspace-undo :actions]))
                                 "the switch is done"))

    (ptk/emit! store dwu/undo)
    (await (async/wait-for-store store #(= "#7b2222" (fill-color store))
                                 "the fill uses the local value of `red` again"))
    (t/is (= source (tokens-source store))
          "One undo brings back the tokens source with the value it gave")

    (rx/dispose! store)))

(t/deftest ^:async unlinking-the-tokens-source-library-restores-the-local-tokens
  (let [library (setup-library)
        file    (setup-file)
        store   (ths/setup-store file {:libraries [library]})]
    (await (use-library-tokens store library))

    (let [calls  (atom [])
          calls$ (rx/subject)]
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub (fn [cmd _]
                               (swap! calls conj cmd)
                               (rx/push! calls$ cmd)
                               (rx/observe-on :async (rx/of []))))}
         ;; The same events the libraries dialog emits on unlink
         (ptk/emit! store
                    (dwl/unlink-file-from-library (:id file) (:id library))
                    (dwl/sync-file (:id file) (:id library))
                    (dwtl/set-tokens-source (:id file)))
         ;; The unlink event dissocs the library before its watch runs, so the
         ;; store cannot tell when the chain ended. The chain's second call
         ;; (`get-file-libraries`) is the proof that it ran inside the mock;
         ;; wait for it, and keep the store signal for the token resolution.
         (await (async/wait-for #(and (= "#7b2222" (fill-color store))
                                      (some #{:get-file-libraries} @calls))
                                "the unlink flow completes and the local tokens resolve"
                                {:signal (rx/merge calls$ (ptk/input-stream store))})))))

    (t/is (nil? (tokens-source store)))
    (t/is (contains? (active-set-ids store) (cthi/id :local-set))
          "Unlinking the library keeps the local set active")
    (t/is (= "#7b2222" (fill-color store)))

    (rx/dispose! store)))


(defn- setup-linked-tokens
  [& [on-error]]
  (let [file    (setup-file)
        load-id (uuid/next)
        library (setup-library)
        link-id [load-id (uuid/next)]
        library (assoc library :library-of (:id file) :library-link-id link-id :is-indirect false)
        opts    (cond-> {:libraries [library]} on-error (assoc :on-error on-error))
        store   (ths/setup-store file opts)]
    (ptk/emit! store #(assoc % :workspace-load-id load-id))
    {:file-id (:id file) :library library :link-id link-id :store store}))

(t/deftest ^:async unlinking-a-direct-route-resets-the-source-even-if-reachable
  (let [{:keys [file-id library store]} (setup-linked-tokens)
        lib-id (:id library)]
    (try
      (await (use-library-tokens store library))
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [cmd _]
                     (rx/observe-on :asap
                                    (rx/of (case cmd
                                             :unlink-file-from-library nil
                                             :get-file-libraries [{:id lib-id :is-indirect true}]
                                             :get-file library
                                             :get-file-object-thumbnails {})))))}
         (ptk/emit! store (dwl/unlink-file-from-library file-id lib-id)
                    (dwl/sync-file file-id lib-id)
                    (dwtl/set-tokens-source file-id))
         (await (async/wait-for-store store #(and (get-in @store [:files lib-id :data])
                                                  (= "#7b2222" (fill-color store)))
                                      "the indirect library reloads and local tokens resolve"))
         (t/is (get-in @store [:files lib-id :is-indirect]))
         (t/is (nil? (tokens-source store)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async unlink-inventory-cannot-detach-a-reconfirmed-library
  (let [{:keys [file-id library link-id store]} (setup-linked-tokens)
        lib-id    (:id library)
        unlinked  (rx/subject)
        relinked  (rx/subject)
        requested (atom 0)]
    (try
      (await (use-library-tokens store library))
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [cmd _]
                     (->> (case cmd
                            :unlink-file-from-library (rx/of nil)
                            :link-file-to-library (rx/of [])
                            :get-file-libraries
                            (if (= 1 (swap! requested inc))
                              (rx/take 1 unlinked)
                              (rx/take 1 relinked))
                            :get-file (rx/of (assoc library :revn 1))
                            :get-file-object-thumbnails (rx/of {}))
                          (rx/observe-on :asap))))}
         (ptk/emit! store (dwl/unlink-file-from-library file-id lib-id))
         (await (async/wait-for #(= 1 @requested) "the unlink inventory is in flight"))
         (ptk/emit! store (dwl/link-file-to-library file-id lib-id))
         (await (async/wait-for #(= 2 @requested) "the confirmed relink waits for its own inventory"))
         (rx/push! unlinked [])
         (await (async/settle))
         (t/is (nil? (get-in @store [:files lib-id])))
         (t/is (= lib-id (tokens-source store)))
         (t/is (= "#00ff00" (fill-color store)))
         (rx/push! relinked [{:id lib-id :is-indirect false}])
         (await (async/wait-for-store store #(= 1 (get-in @store [:files lib-id :revn]))
                                      "the reconfirmed library loads"))
         (t/is (not= link-id (get-in @store [:files lib-id :library-link-id])))))
      (finally
        (rx/end! unlinked)
        (rx/end! relinked)
        (rx/dispose! store)))))

(defn- ^:async check-failed-unlink
  [failing-command]
  (let [failure (atom nil)
        cause   (ex-info "Unlink request failed" {:type :network})
        {:keys [file-id library store]} (setup-linked-tokens #(reset! failure %))
        lib-id  (:id library)]
    (try
      (await (use-library-tokens store library))
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [cmd _]
                     (rx/observe-on :asap
                                    (if (= cmd failing-command) (rx/throw cause) (rx/of nil)))))}
         (ptk/emit! store (dwl/unlink-file-from-library file-id lib-id))
         (await (async/wait-for #(identical? cause @failure) "the request failure reaches the store"))
         (t/is (nil? (get-in @store [:files lib-id])))
         (t/is (= lib-id (tokens-source store)))
         (t/is (= "#00ff00" (fill-color store)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async failed-unlink-rpc-does-not-undo-local-removal
  (await (check-failed-unlink :unlink-file-from-library)))

(t/deftest ^:async failed-unlink-inventory-does-not-undo-local-removal
  (await (check-failed-unlink :get-file-libraries)))

(t/deftest ^:async unlink-inventory-cannot-install-a-library-in-a-later-opening
  (let [{:keys [file-id library store]} (setup-linked-tokens)
        lib-id    (:id library)
        inventory (rx/subject)
        listing   (atom false)]
    (try
      (await (use-library-tokens store library))
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [cmd _]
                     (rx/observe-on :asap
                                    (case cmd
                                      :unlink-file-from-library (rx/of nil)
                                      :get-file-libraries
                                      (do (reset! listing true) (rx/take 1 inventory))))))}
         (ptk/emit! store (dwl/unlink-file-from-library file-id lib-id))
         (await (async/wait-for #(deref listing) "the unlink inventory is in flight"))
         (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
         (rx/push! inventory [{:id lib-id :is-indirect true}])
         (await (async/settle))
         (t/is (nil? (get-in @store [:files lib-id])))
         (t/is (= lib-id (tokens-source store)))
         (t/is (= "#00ff00" (fill-color store)))))
      (finally
        (rx/end! inventory)
        (rx/dispose! store)))))

(defn- ^:async check-unlink-after-load-drops-library
  [keeps-route?]
  (let [{:keys [file-id library store]} (setup-linked-tokens)
        lib-id    (:id library)
        direct    (rx/subject)
        unlink    (rx/subject)
        listed    (atom 0)
        reads     (atom 0)]
    (try
      (await (use-library-tokens store library))
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [cmd _]
                     (->> (case cmd
                            :link-file-to-library (rx/of [])
                            :unlink-file-from-library (rx/of nil)
                            :get-file-libraries (case (swap! listed inc)
                                                  1 (rx/of [{:id lib-id :is-indirect false}])
                                                  2 (rx/take 1 unlink)
                                                  3 (rx/of []))
                            :get-file (if (= 1 (swap! reads inc)) (rx/take 1 direct) (rx/of library))
                            :get-file-object-thumbnails (rx/of {}))
                          (rx/observe-on :asap))))}
         (ptk/emit! store (dwl/link-file-to-library file-id lib-id))
         (await (async/wait-for #(= 1 @reads) "a library load is in flight"))
         (ptk/emit! store (dwl/unlink-file-from-library file-id lib-id))
         (await (async/wait-for #(= 2 @listed) "the unlink inventory is in flight"))
         (rx/error! direct (ex-info "Dependency unavailable" {:type :not-found}))
         (await (async/wait-for-store store #(nil? (get-in @store [:files lib-id]))
                                      "unlink removes the dependency before the stale read returns"))
         (t/is (= lib-id (tokens-source store)))
         (rx/push! unlink (if keeps-route? [{:id lib-id :is-indirect true}] []))
         (when keeps-route?
           (await (async/wait-for-store store #(some? (get-in @store [:files lib-id :data]))
                                        "the indirect library reloads")))
         (await (async/settle))
         (t/is (= keeps-route? (some? (get-in @store [:files lib-id :data]))))
         (t/is (= lib-id (tokens-source store)))
         (t/is (= "#00ff00" (fill-color store)))))
      (finally
        (rx/end! unlink)
        (rx/dispose! store)))))

(t/deftest ^:async stale-read-cannot-reinstall-an-unlinked-library
  (await (check-unlink-after-load-drops-library false)))

(t/deftest ^:async stale-read-cannot-block-an-indirect-reload
  (await (check-unlink-after-load-drops-library true)))

(defn- ^:async check-indirect-route-during-unlink
  [order]
  (let [library    (setup-library)
        a          (:id library)
        b          (uuid/next)
        file       (-> (setup-file) (ctho/add-text :label "A"))
        page-id    (cthf/current-page-id file)
        rect-id    (cthi/id :rect1)
        label-id   (cthi/id :label)
        load-id    (uuid/next)
        link-id    [load-id a]
        color      (uuid/next)
        typography (uuid/next)
        run-path   [:content :children 0 :children 0 :children 0]
        synced     (js/Date. 1)
        local-sync (js/Date. 2)
        marked     (js/Date. 3)
        unlink-rpc (rx/subject)
        unlink     (rx/subject)
        link       (rx/subject)
        failure    (atom nil)
        broken     (ex-info "Inventory unavailable" {:type :network})
        listed     (atom 0)]
    (await
     (thps/with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (let [data (-> (:data file)
                        (assoc :id file-id :tokens-source a
                               :own-tokens-status (ctht/get-tokens-status file)
                               :tokens-status (ctht/get-tokens-status library))
                        (update-in [:pages-index page-id :objects rect-id :fills 0]
                                   assoc :fill-color "#00ff00" :fill-color-ref-file a :fill-color-ref-id color)
                        (update-in (into [:pages-index page-id :objects label-id] run-path)
                                   assoc :typography-ref-file a :typography-ref-id typography))]
           (ptk/emit! store (thps/open-file file-id page-id data)
                      #(-> %
                           (assoc :workspace-load-id load-id)
                           (assoc-in [:files a] (assoc library :library-of file-id :library-link-id link-id
                                                       :is-indirect false :revn 3 :vern 1)))
                      (dwl/unlink-file-from-library file-id (if (= :concurrent-sync order) (uuid/next) a)))
           (when (not= :unconfirmed order)
             (await (async/wait-for #(= 1 @listed) "the unlink inventory is requested")))
           (let [has-route (not (contains? #{:absent :unconfirmed} order))
                 fresh     (cond-> [{:id b :is-indirect false}]
                             has-route (conj {:id a :is-indirect true :synced-at synced :deleted-at marked
                                              :revn 5 :vern 2}))]
             (case order
               :unconfirmed
               (do (ptk/emit! store (dwl/link-file-to-library file-id b))
                   (await (async/wait-for #(= 1 @listed) "the link inventory starts before the unlink confirms"))
                   (rx/push! link fresh)
                   (await (async/wait-for-store store #(some? (get-in @store [:files b :data]))
                                                "the link inventory has been applied"))
                   (ptk/emit! store ::dps/force-persist)
                   (await (async/settle))
                   (t/is (= a (tokens-source store)))
                   (t/is (not-any? (comp #{:update-file-v2} first) @requests))
                   (rx/push! unlink-rpc nil)
                   (await (async/wait-for #(= 2 @listed) "the unlink confirms and requests a fresh inventory"))
                   (rx/push! unlink fresh)
                   (await (async/settle)))

               (do
                 (ptk/emit! store (dwl/link-file-to-library file-id b))
                 (await (async/wait-for #(= 2 @listed) "the new link is confirmed but its inventory is pending"))
                 (when (= :concurrent-sync order)
                   (ptk/emit! store #(assoc-in % [:files a :synced-at] local-sync)))
                 (when (contains? #{:old-first :failed :absent} order)
                   (rx/push! unlink [])
                   (await (async/settle))
                   (t/is (nil? (get-in @store [:files a])))
                   (t/is (= a (tokens-source store))))
                 (if (= :failed order)
                   (do (rx/error! link broken)
                       (await (async/wait-for-store store #(= :warning (get-in @store [:notification :level]))
                                                    "the inventory failure warns locally")))
                   (do (rx/push! link fresh)
                       (await (async/wait-for-store store #(some? (get-in @store [:files b :data]))
                                                    "the current inventory loads B"))
                       (when (contains? #{:new-first :concurrent-sync} order)
                         (rx/push! unlink [])
                         (await (async/settle)))))))
             (ptk/emit! store ::dps/force-persist)
             (await (async/settle))
             (let [local (get-in @store [:files file-id :data :pages-index page-id :objects])]
               (t/is (= a (tokens-source store)))
               (t/is (= a (get-in local [rect-id :fills 0 :fill-color-ref-file])))
               (t/is (= a (get-in local (into [label-id] (conj run-path :typography-ref-file))))))
             (t/is (not-any? (comp #{:update-file-v2} first) @requests))
             (t/is (not-any? (comp #{:update-file-library-sync-status} first) @requests))
             (t/is (nil? @failure))
             (let [linked (get-in @store [:files a])]
               (cond
                 (= :concurrent-sync order)
                 (t/is (= [link-id (:data library) 3 1 true local-sync marked]
                          ((juxt :library-link-id :data :revn :vern :is-indirect :synced-at :deleted-at) linked)))

                 (contains? #{:old-first :new-first} order)
                 (do (t/is (not= link-id (:library-link-id linked)))
                     (t/is (= [(:data library) true synced marked]
                              ((juxt :data :is-indirect :synced-at :deleted-at) linked))))

                 :else (t/is (nil? linked)))))))
       (fn [cmd {:keys [id revn vern]}]
         (->> (case cmd
                :unlink-file-from-library (if (= :unconfirmed order) (rx/take 1 unlink-rpc) (rx/of nil))
                :link-file-to-library (rx/of [a])
                :get-file-libraries (let [first? (= 1 (swap! listed inc))]
                                      (rx/take 1 (if (= first? (not= :unconfirmed order)) unlink link)))
                :get-linked-library (rx/of (assoc library :deleted-at marked))
                :get-file (rx/of {:id id :data {}})
                :get-file-object-thumbnails (rx/of {})
                :update-file-v2 (rx/of (thps/save-response revn vern)))
              (rx/observe-on :asap)))
       #(reset! failure %)))))

(t/deftest ^:async an-early-unlink-inventory-cannot-clean-a-possible-indirect-route
  (await (check-indirect-route-during-unlink :old-first)))

(t/deftest ^:async a-late-unlink-inventory-cannot-clean-a-confirmed-indirect-route
  (await (check-indirect-route-during-unlink :new-first)))

(t/deftest ^:async an-indirect-route-keeps-a-concurrently-updated-sync-date
  (await (check-indirect-route-during-unlink :concurrent-sync)))

(t/deftest ^:async a-failed-indirect-inventory-does-not-authorize-unlink-cleanup
  (await (check-indirect-route-during-unlink :failed)))

(t/deftest ^:async a-fresh-inventory-can-confirm-the-last-route-is-gone
  (await (check-indirect-route-during-unlink :absent)))

(t/deftest ^:async a-confirmed-unlink-supersedes-the-earlier-link-inventory
  (await (check-indirect-route-during-unlink :unconfirmed)))

(defn- ^:async check-missing-tokens-source
  [lazy?]
  (let [library (-> (setup-library)
                    (ctho/add-simple-component :lib-c :lib-main :lib-main-child))
        id      (:id library)
        file    (-> (setup-file)
                    (cthc/instantiate-component :lib-c :lib-copy :library library)
                    (cths/update-shape :lib-copy :name "Override" :touched #{:name-group}))
        page-id (cthf/current-page-id file)
        rect-id (cthi/id :rect1)
        ready   (atom [])]
    (await
     (thps/with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (let [data (-> (:data file)
                        (assoc :id file-id :tokens-source id
                               :own-tokens-status (ctht/get-tokens-status file)
                               :tokens-status (ctht/get-tokens-status library))
                        (update-in [:pages-index page-id :objects rect-id :fills 0]
                                   assoc :fill-color-ref-file id :fill-color-ref-id (uuid/next)))
               edit (thps/rename page-id rect-id "Independent edit")
               undo (thps/rename page-id rect-id (get-in data [:pages-index page-id :objects rect-id :name]))]
           (rx/subs! #(swap! ready conj @%)
                     (rx/filter (ptk/type? ::dwtc/tokens-ready) (ptk/input-stream store)))
           (ptk/emit! store (thps/open-file file-id page-id data)
                      #(assoc % :workspace-load-id (uuid/next) :features (if lazy? #{"token-values/v1"} #{}))
                      (dwtc/initialize file-id)
                      (#'dw/fetch-libraries file-id #{}))
           (await (async/wait-for-store store #(seq @ready) "the opening settles the page check"))
           (t/is (= (when lazy? :missing-token-source) (some-> @ready first :cause ex-data :code)))
           (t/is (= :warning (get-in @store [:notification :level])))
           (ptk/emit! store ::dps/force-persist)
           (await (async/settle))
           (t/is (nil? (get-in @store [:files id])))
           (t/is (= data (get-in @store [:files file-id :data])))
           (t/is (= 1 (count (filter #(= :get-file-libraries (first %)) @requests))))
           (t/is (not-any? (comp #{:unlink-file-from-library :update-file-v2
                                   :update-file-library-sync-status} first) @requests))
           (ptk/emit! store (dch/commit-changes {:redo-changes [edit] :undo-changes [undo]}))
           (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer])) "the edit is buffered"))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status])) "the edit saves"))
           (let [saves (filterv #(= :update-file-v2 (first %)) @requests)]
             (t/is (= 1 (count saves)))
             (t/is (= [edit] (mapcat :changes (:commits (second (first saves)))))))
           (ptk/emit! store (dwtc/finalize))))
       (fn [cmd {:keys [revn vern]}]
         (->> (case cmd
                :get-file-libraries (rx/of [{:id id :name "Tokens" :is-indirect false}])
                :get-file (rx/throw (ex-info "Unavailable" {:type (if lazy? :network :server-error)}))
                :get-file-object-thumbnails (rx/of {})
                :update-file-v2 (rx/of (thps/save-response revn vern)))
              (rx/observe-on :async)))))))

(t/deftest ^:async a-failed-library-read-does-not-save-token-or-asset-cleanup
  (await (check-missing-tokens-source false)))

(t/deftest ^:async a-missing-lazy-tokens-source-settles-without-corrections-and-allows-edits
  (await (check-missing-tokens-source true)))

(t/deftest ^:async a-tokens-source-loaded-after-the-page-sets-it
  (let [library (setup-library)
        file    (-> (setup-file)
                    (update :data cfo/set-tokens-source (:id library))
                    (update-in [:data :tokens-status]
                               ctos/set-tokens-status #{} #{(cthi/id :library-set)}))
        store   (ths/setup-store file)]
    (ptk/emit! store
               #(update % :features conj "token-values/v1")
               (dwtc/initialize (:id file))
               (dwtc/check-page {:opening? true}))
    (await (async/settle))
    (t/is (= "#7b2222" (fill-color store)) "without the library there are no tokens to set")

    ;; The workspace loads the libraries after the page opens
    (ptk/emit! store
               #(let [load-id (uuid/next)]
                  (-> %
                      (assoc :workspace-load-id load-id)
                      (assoc-in [:files (:id library)]
                                (assoc library :library-of (:id file) :library-link-id [load-id (uuid/next)]))))
               (ptk/data-event :app.main.data.workspace/all-libraries-resolved {:file-id (:id file)}))
    (await (async/wait-for #(= "#00ff00" (fill-color store))
                           "the page is set once the library arrives"
                           {:max-ticks 300}))
    (t/is (= "#00ff00" (fill-color store)))

    (ptk/emit! store (dwtc/finalize))
    (rx/dispose! store)))

;; --- Lazy propagation of library tokens

(defn- setup-file-with-pages
  "`setup-file` with a second page holding a rectangle and a main component
  that apply `red` and keep its value. The first page stays the current one."
  []
  (let [file          (setup-file)
        first-page-id (cthf/current-page-id file)]
    (-> file
        (cthf/add-sample-page :page2)
        (ctho/add-rect :rect2)
        (ctht/apply-token-to-shape :rect2 "red" [:fill] [:fill] "#7b2222")
        (cths/update-shape :rect2 :token-values {:fill "#7b2222"})
        (ctho/add-simple-component :component1 :main-root :main-child)
        (ctht/apply-token-to-shape :main-root "red" [:fill] [:fill] "#7b2222")
        (cths/update-shape :main-root :token-values {:fill "#7b2222"})
        (vary-meta assoc :current-page-id first-page-id))))

(defn- page2-fill
  [store label]
  (let [file (ths/get-file-from-state @store)]
    (-> (cths/get-shape file label :page-label :page2) :fills first :fill-color)))

(defn- page2-read-fill
  "Fill of `label` on the second page as a reader sets it, with the current
  resolution of the tokens."
  [store label]
  (let [data     (:data (ths/get-file-from-state @store))
        page     (dsh/get-page data (cthi/id :page2))
        resolved (get-in @store [::dwtc/snapshot :resolved])
        objects  (cltp/correct-objects page resolved {})]
    (-> (get objects (cthi/id label)) :fills first :fill-color)))

(t/deftest ^:async lazy-library-change-sets-the-other-pages-when-opened
  (let [library (setup-library)
        file    (setup-file-with-pages)
        store   (ths/setup-store file {:libraries [library]})
        token   (ctob/get-token (ctht/get-tokens-lib library) (cthi/id :library-set) (cthi/id :library-red))
        changes (-> (pcb/empty-changes nil)
                    (pcb/with-library-data (:data library))
                    (pcb/set-token (cthi/id :library-set) (cthi/id :library-red)
                                   (assoc token :value "#0000ff")))]
    (await (use-library-tokens store library))
    (await (async/wait-for #(= "#00ff00" (page2-fill store :rect2))
                           "without the feature every page is set" {:max-ticks 200}))

    (ptk/emit! store #(update % :features conj "token-values/v1"))
    (ptk/emit! store (dwntf/handle-library-change
                      {:type :library-change :file-id (:id library) :modified-at (ct/now)
                       :profile-id (uuid/next) :session-id (uuid/next) :revn (inc (:revn library))
                       :changes (:redo-changes changes)}))
    (await (async/wait-for #(= "#0000ff" (fill-color store))
                           "the current page is set"
                           {:max-ticks 300}))

    (t/testing "a reader sees the other page set"
      (await (async/wait-for #(= "#0000ff" (page2-read-fill store :rect2))
                             "the tokens are resolved again"
                             {:max-ticks 300}))
      (t/is (= "#0000ff" (page2-read-fill store :rect2))))

    (t/is (= "#00ff00" (page2-fill store :rect2)) "the other pages wait")
    (t/is (= "#00ff00" (page2-fill store :main-root)) "their main components too")

    (ptk/emit! store
               #(assoc % :current-page-id (cthi/id :page2))
               (dwtc/check-page {:opening? true}))
    (await (async/wait-for #(= "#0000ff" (page2-fill store :rect2))
                           "opening the page sets it"
                           {:max-ticks 300}))
    (t/is (= "#0000ff" (page2-fill store :rect2)))

    (rx/dispose! store)))

;; ----- Changes of the tokens source while the file was closed

(defn- setup-closed-file
  "The library changed at `modified-at`, and a file that uses it as tokens
  source, last synced with it at 2000, whose rectangle on the current page
  and board on another page hold an older value of `red`."
  [modified-at]
  (let [library (-> (setup-library)
                    (assoc :synced-at (js/Date. 2000)
                           :modified-at (js/Date. modified-at)))
        file    (setup-file)
        page-id (cthf/current-page-id file)
        file    (-> file
                    (assoc-in [:data :tokens-source] (:id library))
                    (update-in [:data :tokens-status] ctos/set-tokens-status #{} #{(cthi/id :library-set)})
                    (cthf/add-sample-page :page2)
                    (ctho/add-rect :rect2)
                    (ctht/apply-token-to-shape :rect2 "red" [:fill] [:fill] "#7b2222")
                    (vary-meta assoc :current-page-id page-id))]
    {:library library :file file}))

(defn- ^:async check-source-reselection
  [store file-id lib-id saves available?]
  (ptk/emit! store (dwtl/set-tokens-source file-id))
  (await (async/wait-for-store store #(and (nil? (tokens-source store))
                                           (empty? (get-in @store [:workspace-undo :actions])))
                               "the switch to local tokens finishes"))
  (ptk/emit! store ::dps/force-persist)
  (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status])) "local source saved"))
  (let [snapshot #(select-keys @store [:files :workspace-undo :persistence])
        before   (snapshot)
        sent     (saves)]
    (ptk/emit! store (dwtl/set-tokens-source lib-id))
    (if available?
      (await (async/wait-for-store store #(and (= lib-id (tokens-source store))
                                               (empty? (get-in @store [:workspace-undo :actions])))
                                   "the current library is selectable"))
      (do
        (await (async/settle))
        (t/is (nil? (tokens-source store)))
        (t/is (= before (snapshot)))
        (ptk/emit! store ::dps/force-persist)
        (await (async/settle))
        (t/is (= sent (saves)))))))

(defn- ^:async check-reloaded-source
  [lazy? available?]
  (let [{:keys [file library]} (setup-closed-file 3000)
        page-id   (cthf/current-page-id file)
        rect-id   (cthi/id :rect1)
        lib-id    (:id library)
        load-id   (uuid/next)
        old       (rx/subject)
        reads     (atom 0)
        inventory (atom 0)
        ends      (atom [])
        ready     (atom [])
        before    (thps/rename page-id rect-id "Pending")
        after     (thps/rename page-id rect-id "New edit")]
    (await
     (thps/with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (let [data   (-> (:data file)
                          (assoc :id file-id :pages [page-id])
                          (update :pages-index select-keys [page-id]))
               base   {:id file-id :data data :revn 0 :vern 0}
               queued (pcm/queue-entry [@(thps/rename-commit file-id page-id rect-id "Rectangle" "Pending")])
               fill   #(get-in @store [:files file-id :data :pages-index page-id :objects rect-id :fills 0 :fill-color])
               cached (-> library
                          (assoc :library-of file-id :library-link-id [load-id (uuid/next)])
                          (update-in [:data :tokens-lib] ctob/update-token
                                     (cthi/id :library-set) (cthi/id :library-red)
                                     #(assoc % :value "#0000ff")))
               saves  #(filterv (comp #{:update-file-v2} first) @requests)]
           (rx/subs! #(swap! ends conj @%)
                     (rx/filter (ptk/type? ::dw/all-libraries-resolved) (ptk/input-stream store)))
           (rx/subs! #(swap! ready conj @%)
                     (rx/filter (ptk/type? ::dwtc/tokens-ready) (ptk/input-stream store)))
           (ptk/emit! store (thps/open-file file-id page-id data)
                      #(-> %
                           (assoc :current-team-id (uuid/next) :workspace-load-id load-id
                                  :features (if lazy? #{"token-values/v1"} #{}))
                           (assoc-in [:files lib-id] cached)
                           (assoc-in [:persistence :queue] (conj #queue [] (:id queued)))
                           (assoc-in [:persistence :index (:id queued)] queued))
                      (#'dw/fetch-libraries file-id #{}))
           (await (async/wait-for #(= 1 @reads) "the first opening requests the library"))
           ;; Run the reload's real update without bootstrapping fonts, comments or the renderer.
           (let [init (await (async/->promise (ptk/watch (#'dw/reload-current-file) @store (rx/empty))))]
             (ptk/emit! store (ptk/reify ::dw/initialize-workspace
                                ptk/UpdateEvent
                                (update [_ state] (ptk/update init state)))
                        (#'dw/bundle-fetched {:file-id file-id :file base :thumbnails {}})
                        (dwtc/initialize file-id)
                        (#'dw/fetch-libraries file-id #{})))
           (await (async/wait-for-store store #(and (seq @ends) (seq @ready)) "the new opening settles"))
           (when available?
             (await (async/wait-for-store store #(= "#00ff00" (fill)) "current tokens apply")))
           (rx/push! old cached)
           (rx/end! old)
           (await (async/settle))
           (t/is (= [{:file-id file-id}] @ends))
           (t/is (= lib-id (tokens-source store)))
           (t/is (= "Pending" (get-in @store [:files file-id :data :pages-index page-id :objects rect-id :name])))
           (t/is (= (if available? "#00ff00" "#7b2222") (fill)))
           (if available?
             (t/is (= (ctht/get-tokens-lib library) (dsh/lookup-tokens-lib @store)))
             (do
               (t/is (= (:data cached) (get-in @store [:files lib-id :data])))
               (t/is (nil? (dsh/lookup-tokens-lib @store)))
               (t/is (= (when lazy? :missing-token-source) (some-> @ready first :cause ex-data :code)))
               (t/is (= [before] (dps/pending-file-changes @store base)))))
           (ptk/emit! store (dch/commit-changes {:redo-changes [after] :undo-changes [before]}))
           (await (async/wait-for-store store #(= after (last (dps/pending-file-changes @store base))) "new edit"))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status])) "both saves settle"))
           (let [changes (mapcat :changes (mapcat (comp :commits second) (saves)))]
             (t/is (= before (first changes)))
             (t/is (= after (last changes)))
             (when-not available?
               (t/is (= [before after] changes))))
           (t/is (= available? (= (:workspace-load-id @store)
                                  (first (get-in @store [:files lib-id :library-link-id])))))
           (await (check-source-reselection store file-id lib-id saves available?))
           (ptk/emit! store (dwtc/finalize))))
       (fn [cmd {:keys [revn vern]}]
         (->> (case cmd
                :get-file-libraries (if (or (= 1 (swap! inventory inc)) available?)
                                      (rx/of [(select-keys library [:id :synced-at :modified-at])])
                                      (rx/throw (ex-info "Unavailable" {:type :network})))
                :get-file (if (= 1 (swap! reads inc)) old (rx/of library))
                :get-file-object-thumbnails (rx/of {})
                :update-file-library-sync-status (rx/of nil)
                :update-file-v2 (rx/of (thps/save-response revn vern)))
              (rx/observe-on :async)))))))

(t/deftest ^:async reload-skips-stale-source-after-inventory-failure
  (await (check-reloaded-source false false)))

(t/deftest ^:async lazy-reload-skips-stale-source-after-inventory-failure
  (await (check-reloaded-source true false)))

(t/deftest ^:async reload-propagates-the-new-source
  (await (check-reloaded-source false true)))

(t/deftest ^:async lazy-reload-propagates-the-new-source
  (await (check-reloaded-source true true)))

(defn- other-page-fill-color
  [store file]
  (-> (get-in @store [:files (:id file) :data :pages-index (cthi/id :page2) :objects (cthi/id :rect2)])
      :fills first :fill-color))

(defn- open-file
  "Start the watcher of the token values and tell it the libraries of
  `file` are loaded."
  [store file]
  (ptk/emit! store
             (dwtc/initialize (:id file))
             (ptk/data-event ::dw/all-libraries-resolved {:file-id (:id file)})))

(def ^:private sync-status-calls
  "Params of the requests that record a sync of the file with a library."
  (atom []))

(def ^:private rpc-stub
  ;; Records a request when its stream is subscribed, as the real one sends
  ;; it only then
  (mock/stub
   (fn [cmd params & _]
     (rx/defer (fn []
                 (when (= :update-file-library-sync-status cmd)
                   (swap! sync-status-calls conj params))
                 (rx/of nil))))))

(defn- count-propagations
  "Atom with the number of propagations started in `store`."
  [store]
  (let [total (atom 0)]
    (rx/subs! (fn [_] (swap! total inc))
              (rx/filter (ptk/type? ::dwtp/propagate-workspace-tokens) (ptk/input-stream store)))
    total))

(defn- ^:async wait-propagated
  "Wait for a propagation started in `store` to finish, and for what
  follows it."
  [store total]
  (await (async/wait-for-store store #(and (pos? @total) (empty? (dwtp/running-propagations @store)))
                               "the propagation has finished"))
  (await (async/settle))
  (await (async/settle)))

(t/deftest ^:async opening-a-file-applies-the-tokens-source-changed-while-it-was-closed
  (reset! sync-status-calls [])
  (await
   (mock/with-mocks*
     {rp/cmd!  rpc-stub
      rx/timer mock/timer-mock}
     (let [{:keys [library file]} (setup-closed-file 3000)
           store   (ths/setup-store file {:libraries [library]})
           commits (tohs/watch-commits store)
           total   (count-propagations store)]
       (open-file store file)
       (await (async/wait-for-store store #(= "#00ff00" (other-page-fill-color store file))
                                    "the other page uses the library value of `red`"))
       (t/is (= "#00ff00" (fill-color store)))
       (t/is (every? #(= :local (:source %)) @commits) "the values are saved")
       (t/is (every? #(false? (:save-undo? %)) @commits) "the values are not an undo step")
       (await (wait-propagated store total))
       (ptk/emit! store (dwtc/finalize))
       (rx/dispose! store)))))

(t/deftest ^:async opening-a-file-propagates-a-marked-tokens-source-without-recording-the-sync
  (reset! sync-status-calls [])
  (await
   (mock/with-mocks*
     {rp/cmd!  rpc-stub
      rx/timer mock/timer-mock}
     (let [{:keys [library file]} (setup-closed-file 3000)
           library (assoc library :deleted-at (js/Date. 4000))
           store   (ths/setup-store file {:libraries [library]})
           total   (count-propagations store)]
       (try
         (open-file store file)
         (await (wait-propagated store total))
         (t/is (= "#00ff00" (fill-color store)))
         (t/is (= "#00ff00" (other-page-fill-color store file)))
         (t/is (= (:modified-at library) (get-in @store [:files (:id library) :synced-at])))
         (t/is (empty? @sync-status-calls))
         (finally
           (ptk/emit! store (dwtc/finalize))
           (rx/dispose! store)))))))

(t/deftest ^:async opening-a-file-again-does-not-propagate-the-same-tokens
  (reset! sync-status-calls [])
  (await
   (mock/with-mocks*
     {rp/cmd!  rpc-stub
      rx/timer mock/timer-mock}
     (let [{:keys [library file]} (setup-closed-file 3000)
           store (ths/setup-store file {:libraries [library]})
           total (count-propagations store)]
       (open-file store file)
       (await (wait-propagated store total))
       (t/is (= [{:file-id (:id file) :library-id (:id library)}] @sync-status-calls)
             "the server knows the file is in sync")

       (open-file store file)
       (await (async/settle))
       (t/is (= 1 @total))

       (swap! store assoc-in [:files (:id library) :modified-at] (js/Date. 4000))
       (open-file store file)
       (t/is (= 2 @total) "a later change of the library is propagated")
       (await (wait-propagated store total))
       (ptk/emit! store (dwtc/finalize))
       (rx/dispose! store)))))

(t/deftest ^:async the-sync-with-the-tokens-source-keeps-its-pending-updates
  (reset! sync-status-calls [])
  (await
   (mock/with-mocks*
     {rp/cmd!  rpc-stub
      rx/timer mock/timer-mock}
     (let [{:keys [library file]} (setup-closed-file 3000)
           page-id (cthf/current-page-id file)
           ;; The file uses a component changed after the last sync
           library (-> library
                       (ctho/add-simple-component :lib-c :lib-main :lib-main-child)
                       (assoc-in [:data :components (cthi/id :lib-c) :modified-at] (js/Date. 3000)))
           file    (-> file
                       (cthc/instantiate-component :lib-c :lib-copy :library library)
                       (vary-meta assoc :current-page-id page-id))
           store   (ths/setup-store file {:libraries [library]})
           total   (count-propagations store)]
       (open-file store file)
       (await (wait-propagated store total))
       (t/is (= "#00ff00" (fill-color store)))
       (t/is (empty? @sync-status-calls))
       (t/is (= [(cthi/id :lib-c)]
                (mapv :asset-id (dwl/assets-need-sync (dsh/lookup-file @store (:id library))
                                                      (dsh/lookup-file-data @store))))
             "the update of the component is still offered")
       (ptk/emit! store (dwtc/finalize))
       (rx/dispose! store)))))

(t/deftest ^:async a-failed-propagation-of-the-tokens-source-is-not-recorded
  (reset! sync-status-calls [])
  (await
   (mock/with-mocks*
     {rp/cmd!           rpc-stub
      rx/timer          mock/timer-mock
      dwta/resolve-sets (mock/stub (fn [& _] (rx/throw (ex-info "resolution failed" {}))))}
     (let [{:keys [library file]} (setup-closed-file 3000)
           store (ths/setup-store file {:libraries [library] :on-error (constantly nil)})
           total (count-propagations store)]
       (open-file store file)
       (await (wait-propagated store total))
       (t/is (empty? @sync-status-calls) "the next opening tries again")
       (ptk/emit! store (dwtc/finalize))
       (rx/dispose! store)))))

(t/deftest ^:async an-interrupted-propagation-of-the-tokens-source-is-not-recorded
  (reset! sync-status-calls [])
  (await
   (mock/with-mocks*
     {rp/cmd!  rpc-stub
      rx/timer mock/timer-mock}
     (let [{:keys [library file]} (setup-closed-file 3000)
           library (update-in library [:data :tokens-lib]
                              #(-> %
                                   (ctob/add-set (ctob/make-token-set :id (cthi/new-id! :other-set)
                                                                      :name "other-set"))
                                   (ctob/add-token (cthi/id :other-set)
                                                   (ctob/make-token :id (cthi/new-id! :other-blue)
                                                                    :name "blue"
                                                                    :type :color
                                                                    :value "#0000ff"))))
           store   (ths/setup-store file {:libraries [library]})
           total   (count-propagations store)]
       (open-file store file)
       ;; The user activates another set while the tokens resolve
       (ptk/emit! store (dwtl/toggle-token-set (cthi/id :other-set)))
       (await (wait-propagated store total))
       (await (async/settle))
       (t/is (empty? @sync-status-calls) "the next opening tries again")
       (ptk/emit! store (dwtc/finalize))
       (rx/dispose! store)))))

(t/deftest ^:async the-tokens-source-waits-for-the-page-opened-meanwhile
  (reset! sync-status-calls [])
  (await
   (mock/with-mocks*
     {rp/cmd!  rpc-stub
      rx/timer mock/timer-mock}
     (let [{:keys [library file]} (setup-closed-file 3000)
           page1 (cthf/current-page-id file)
           page2 (cthi/id :page2)
           store (ths/setup-store file {:libraries [library]})
           _     (swap! store assoc :features #{"render-wasm/v1"})
           total (count-propagations store)]
       (ptk/emit! store
                  (dwtc/initialize (:id file))
                  (ptk/data-event ::dwpg/initialized page1)
                  (ptk/data-event ::dw/all-libraries-resolved {:file-id (:id file)}))
       (t/is (= 0 @total) "the shapes of the page are loading")

       ;; The user leaves the page, and its shapes arrive before the next
       ;; page opens
       (swap! store dissoc :current-page-id)
       (ptk/emit! store (dw/page-shapes-loaded page1))
       (t/is (= 0 @total) "no page is open")

       (swap! store assoc :current-page-id page2)
       (ptk/emit! store (ptk/data-event ::dwpg/initialized page2))
       (t/is (= 0 @total) "the shapes of the new page are loading")

       (ptk/emit! store (dw/page-shapes-loaded page2))
       (t/is (= 1 @total))
       (await (wait-propagated store total))
       (ptk/emit! store (dwtc/finalize))
       (rx/dispose! store)))))

(t/deftest ^:async opening-a-file-in-sync-with-its-tokens-source-changes-nothing
  (let [{:keys [library file]} (setup-closed-file 1000)
        store   (ths/setup-store file {:libraries [library]})
        commits (tohs/watch-commits store)]
    (open-file store file)
    (await (async/settle))
    (t/is (empty? @commits))
    (t/is (empty? (dwtp/running-propagations @store)))
    (ptk/emit! store (dwtc/finalize))
    (rx/dispose! store)))

(t/deftest ^:async opening-a-file-without-edit-permission-changes-nothing
  (let [{:keys [library file]} (setup-closed-file 3000)
        store   (ths/setup-store file {:libraries [library]})
        _       (swap! store assoc :permissions {:can-edit false})
        commits (tohs/watch-commits store)]
    (open-file store file)
    (await (async/settle))
    (t/is (empty? @commits))
    (t/is (empty? (dwtp/running-propagations @store)))
    (ptk/emit! store (dwtc/finalize))
    (rx/dispose! store)))

(t/deftest ^:async marked-source-cannot-be-reselected-after-returning-to-local-tokens
  (let [library (setup-library)
        file    (setup-file)
        store   (ths/setup-store file {:libraries [library]})]
    (try
      (await (use-library-tokens store library))
      (ptk/emit! store #(assoc-in % [:files (:id library) :deleted-at] (js/Date.)))
      (t/is (= (:data library) (dsh/lookup-tokens-source-data @store)))
      (ptk/emit! store (dwtl/set-tokens-source nil))
      (await (async/wait-for-store store #(= "#7b2222" (fill-color store)) "nil restores local tokens"))
      (ptk/emit! store (dwtl/set-tokens-source (:id library)))
      (await (async/settle))
      (t/is (nil? (tokens-source store)))
      (t/is (= "#7b2222" (fill-color store)))
      (finally (rx/dispose! store)))))

(t/deftest ^:async missing-external-source-does-not-reset-the-current-source
  (let [library (setup-library)
        store   (ths/setup-store (setup-file) {:libraries [library]})]
    (try
      (await (use-library-tokens store library))
      (ptk/emit! store (dwtl/set-tokens-source (uuid/next)))
      (await (async/settle))
      (t/is (= (:id library) (tokens-source store)))
      (t/is (= "#00ff00" (fill-color store)))
      (finally (rx/dispose! store)))))

(t/deftest ^:async undo-cannot-restore-a-marked-source-that-failed-to-load
  (let [library (setup-library)
        lib-id  (:id library)
        file    (setup-file)
        page-id (cthf/current-page-id file)
        rect-id (cthi/id :rect1)]
    (await
     (thps/with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (let [data  (assoc (:data file) :id file-id :tokens-source lib-id
                            :own-tokens-status (ctht/get-tokens-status file)
                            :tokens-status (ctht/get-tokens-status library))
               edit  (thps/rename page-id rect-id "Independent edit")
               undo  (thps/rename page-id rect-id (get-in data [:pages-index page-id :objects rect-id :name]))
               saved #(->> @requests
                           (filter (comp #{:update-file-v2} first))
                           (mapcat (comp :commits second))
                           (mapcat :changes))]
           (ptk/emit! store (thps/open-file file-id page-id data)
                      #(assoc % :workspace-load-id (uuid/next))
                      (tohs/watch-undo-stack)
                      (#'dw/fetch-libraries file-id #{}))
           (await (async/wait-for-store store #(= :warning (get-in @store [:notification :level]))
                                        "the scoped library read failed"))
           (t/is (= [:get-file-libraries :get-linked-library] (mapv first @requests)))
           (t/is (nil? (dsh/lookup-file @store lib-id)))
           (t/is (= lib-id (tokens-source store)))
           (ptk/emit! store (dwtl/set-tokens-source file-id))
           (await (async/wait-for-store store #(and (= 0 (get-in @store [:workspace-undo :index]))
                                                    (empty? (get-in @store [:workspace-undo :actions])))
                                        "returning to local tokens enters history"))
           (t/is (nil? (tokens-source store)))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status])) "local source saved"))
           (let [before (select-keys @store [:files :workspace-undo :persistence])
                 prior  (vec (saved))]
             (t/is (some #(and (= :set-tokens-source (:type %)) (= file-id (:library-id %))) prior))
             (ptk/emit! store dwu/undo)
             (await (async/settle))
             (t/is (= before (select-keys @store [:files :workspace-undo :persistence])))
             (ptk/emit! store (dch/commit-changes {:redo-changes [edit] :undo-changes [undo]}))
             (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer])) "edit buffered"))
             (ptk/emit! store ::dps/force-persist)
             (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status])) "edit saved"))
             (t/is (= (conj prior edit) (saved))))))
       (fn [cmd {:keys [revn vern]}]
         (->> (case cmd
                :get-file-libraries (rx/of [{:id lib-id :deleted-at (js/Date.)}])
                :get-linked-library (rx/throw (ex-info "Unavailable" {:type :not-found}))
                :update-file-v2 (rx/of (thps/save-response revn vern)))
              (rx/observe-on :async)))))))

(t/deftest ^:async refusing-a-marked-source-leaves-only-the-next-edit-to-save
  (let [library (setup-library)
        file    (setup-file)
        page-id (cthf/current-page-id file)
        rect-id (cthi/id :rect1)]
    (await
     (thps/with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (let [data (assoc (:data file) :id file-id)
               edit (thps/rename page-id rect-id "Independent edit")
               undo (thps/rename page-id rect-id (get-in data [:pages-index page-id :objects rect-id :name]))]
           (ptk/emit! store (thps/open-file-with-library file-id (:id library) page-id data (:data library))
                      #(assoc-in % [:files (:id library) :deleted-at] (js/Date.)))
           (let [before (select-keys @store [:files :persistence :workspace-undo])]
             (ptk/emit! store (dwtl/set-tokens-source (:id library)))
             (await (async/settle))
             (t/is (= before (select-keys @store [:files :persistence :workspace-undo]))))
           (ptk/emit! store (dch/commit-changes {:redo-changes [edit] :undo-changes [undo]}))
           (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer])) "edit buffered"))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status])) "edit saved"))
           (t/is (= [edit] (mapcat :changes (mapcat (comp :commits second) @requests))))))
       (fn [_ {:keys [revn vern]}]
         (rx/observe-on :async (rx/of (thps/save-response revn vern))))))))
