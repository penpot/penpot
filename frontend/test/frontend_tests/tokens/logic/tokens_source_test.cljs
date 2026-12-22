;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.tokens.logic.tokens-source-test
  (:require
   [app.common.files.tokens :as cfo]
   [app.common.logic.tokens-propagation :as cltp]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.test-helpers.tokens :as ctht]
   [app.common.time :as ct]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.helpers :as dsh]
   [app.main.data.persistence :as dps]
   [app.main.data.websocket :as dws]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.notifications :as dwntf]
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

(t/deftest ^:async unlinking-the-tokens-source-restores-activation-without-propagating
  (let [library (setup-library)
        file    (setup-file)
        page-id (cthf/current-page-id file)
        rect-id (cthi/id :rect1)
        lib-id  (:id library)
        load-id (uuid/next)]
    (await
     (thps/with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (let [file-data   (-> (:data file)
                               (assoc :id file-id
                                      :tokens-source lib-id
                                      :own-tokens-status (ctht/get-tokens-status file)
                                      :tokens-status (ctht/get-tokens-status library))
                               (assoc-in [:pages-index page-id :objects rect-id :fills 0 :fill-color] "#00ff00"))
               propagation (atom [])
               sub         (->> (ptk/input-stream store)
                                (rx/map ptk/type)
                                (rx/filter #{::dwtp/with-propagation ::dwtp/propagate-workspace-tokens})
                                (rx/subs! #(swap! propagation conj %)))]
           (try
             (ptk/emit! store (thps/open-file file-id page-id file-data)
                        #(-> %
                             (assoc :workspace-load-id load-id)
                             (update-in [:files file-id] with-meta (meta file))
                             (assoc-in [:files lib-id] (assoc library :library-of file-id
                                                              :library-link-id [load-id lib-id]
                                                              :is-indirect false)))
                        (dwl/unlink-file-from-library file-id lib-id))
             (await (async/wait-for-store store #(nil? (get-in @store [:files lib-id]))
                                          "the unlink inventory is installed"))
             (ptk/emit! store ::dps/force-persist)
             (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests)
                                    "the local token activation is saved" {:signal requests$}))
             (await (async/settle))
             (let [changes (into [] (comp (filter (comp #{:update-file-v2} first))
                                          (mapcat (comp :commits second))
                                          (mapcat :changes))
                                 @requests)
                   shape   (cths/get-shape (ths/get-file-from-state @store) :rect1)]
               (t/is (some #(and (= :set-tokens-source (:type %)) (nil? (:library-id %))) changes))
               (t/is (some #(= :set-tokens-status (:type %)) changes))
               (t/is (not-any? #(= rect-id (:id %)) changes))
               (t/is (nil? (tokens-source store)))
               (t/is (contains? (active-set-ids store) (cthi/id :local-set)))
               (t/is (= {:fill "red"} (:applied-tokens shape)))
               (t/is (= "#00ff00" (fill-color store)))
               (t/is (empty? @propagation)))
             (ptk/emit! store (dwtp/propagate-workspace-tokens))
             (await (async/wait-for-store store #(= "#7b2222" (fill-color store))
                                          "a later propagation applies the local token"))
             (finally
               (rx/dispose! sub)))))
       (fn [cmd {:keys [revn vern]}]
         (rx/observe-on :asap
                        (rx/of (case cmd
                                 :unlink-file-from-library nil
                                 :get-file-libraries []
                                 :update-file-v2 (thps/save-response revn vern)))))))))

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

(t/deftest ^:async unlinking-a-direct-route-keeps-the-reachable-tokens-source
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
                                             :get-file-libraries [{:id lib-id :is-indirect true}])))))}
         (ptk/emit! store (dwl/unlink-file-from-library file-id lib-id))
         (await (async/wait-for-store store #(true? (get-in @store [:files lib-id :is-indirect]))
                                      "the library remains reachable through the other route"))
         (t/is (= lib-id (tokens-source store)))
         (t/is (= "#00ff00" (fill-color store)))))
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
         (t/is (= link-id (get-in @store [:files lib-id :library-link-id])))
         (t/is (= lib-id (tokens-source store)))
         (t/is (= "#00ff00" (fill-color store)))
         (rx/push! relinked [{:id lib-id :is-indirect false}])
         (await (async/wait-for-store store #(= 1 (get-in @store [:files lib-id :revn]))
                                      "the reconfirmed library loads"))
         (t/is (= link-id (get-in @store [:files lib-id :library-link-id])))))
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
         (t/is (= library (get-in @store [:files lib-id])))
         (t/is (= lib-id (tokens-source store)))
         (t/is (= "#00ff00" (fill-color store)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async a-failed-unlink-rpc-does-not-change-the-tokens-source
  (await (check-failed-unlink :unlink-file-from-library)))

(t/deftest ^:async a-failed-unlink-inventory-does-not-change-the-tokens-source
  (await (check-failed-unlink :get-file-libraries)))

(defn- ^:async check-obsolete-unlink
  [replace-context]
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
         (ptk/emit! store #(replace-context % file-id))
         (rx/push! inventory [])
         (await (async/settle))
         (t/is (= lib-id (tokens-source store)))
         (t/is (= "#00ff00" (fill-color store)))))
      (finally
        (rx/end! inventory)
        (rx/dispose! store)))))

(t/deftest ^:async unlink-inventory-cannot-edit-a-later-opening
  (await (check-obsolete-unlink (fn [state _] (assoc state :workspace-load-id (uuid/next))))))

(t/deftest ^:async unlink-inventory-cannot-edit-a-replaced-file-version
  (await (check-obsolete-unlink (fn [state file-id] (update-in state [:files file-id :vern] (fnil inc 0))))))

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
                            :get-file (do (swap! reads inc) (rx/take 1 direct))
                            :get-file-object-thumbnails (rx/of {}))
                          (rx/observe-on :asap))))}
         (ptk/emit! store (dwl/link-file-to-library file-id lib-id))
         (await (async/wait-for #(= 1 @reads) "a library load is in flight"))
         (ptk/emit! store (dwl/unlink-file-from-library file-id lib-id))
         (await (async/wait-for #(= 2 @listed) "the unlink inventory is in flight"))
         (rx/error! direct (ex-info "Dependency unavailable" {:type :not-found}))
         (await (async/wait-for-store store #(nil? (get-in @store [:files lib-id]))
                                      "the library load drops the missing dependency without editing"))
         (t/is (= lib-id (tokens-source store)))
         (rx/push! unlink (if keeps-route? [{:id lib-id :is-indirect true}] []))
         (if keeps-route?
           (do (await (async/settle))
               (t/is (= lib-id (tokens-source store))))
           (await (async/wait-for-store store #(nil? (tokens-source store))
                                        "confirmed unlink restores the local tokens source")))
         (t/is (= "#00ff00" (fill-color store)))))
      (finally
        (rx/end! unlink)
        (rx/dispose! store)))))

(t/deftest ^:async unlink-can-restore-the-local-source-after-a-read-drops-the-library
  (await (check-unlink-after-load-drops-library false)))

(t/deftest ^:async a-local-drop-is-not-proof-that-unlink-lost-the-last-route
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
                      (if (= :automatic order)
                        (dwl/library-load-failed file-id {:id a :is-indirect false}
                                                 (ex-info "Broken library" {:type :server-error}))
                        (dwl/unlink-file-from-library file-id a)))
           (when (not= :unconfirmed order)
             (await (async/wait-for #(= 1 @listed) "the unlink inventory is requested")))
           (let [has-route (not (contains? #{:absent :automatic :unconfirmed} order))
                 fresh     (cond-> [{:id b :is-indirect false}]
                             has-route (conj {:id a :is-indirect true :synced-at synced :deleted-at marked
                                              :revn 5 :vern 2}))]
             (case order
               :automatic
               (do (rx/push! unlink [])
                   (await (async/wait-for-store store #(nil? (get-in @store [:files a]))
                                                "automatic unlink removes only the library entry")))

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
                   (await (async/wait-for-store store #(nil? (tokens-source store))
                                                "the fresh inventory admits cleanup")))

               (do
                 (ptk/emit! store (dwl/link-file-to-library file-id b))
                 (await (async/wait-for #(= 2 @listed) "the new link is confirmed but its inventory is pending"))
                 (when (= :concurrent-sync order)
                   (ptk/emit! store #(assoc-in % [:files a :synced-at] local-sync)))
                 (when (contains? #{:old-first :failed :absent} order)
                   (rx/push! unlink [])
                   (await (async/settle))
                   (t/is (= link-id (get-in @store [:files a :library-link-id])))
                   (t/is (= a (tokens-source store))))
                 (if (= :failed order)
                   (do (rx/error! link broken)
                       (await (async/wait-for #(identical? broken @failure) "the inventory failure is reported")))
                   (do (rx/push! link fresh)
                       (await (async/wait-for-store store #(some? (get-in @store [:files b :data]))
                                                    "the current inventory loads B"))
                       (when (contains? #{:new-first :concurrent-sync} order)
                         (rx/push! unlink [])
                         (await (async/settle)))))))
             (ptk/emit! store ::dps/force-persist)
             (if (contains? #{:absent :unconfirmed} order)
               (do (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests)
                                          "the confirmed loss of the last route is saved"))
                   (t/is (nil? (tokens-source store)))
                   (t/is (= 1 (count (filter (comp #{:update-file-v2} first) @requests)))))
               (do
                 (await (async/settle))
                 (let [local (get-in @store [:files file-id :data :pages-index page-id :objects])]
                   (t/is (= a (tokens-source store)))
                   (t/is (= a (get-in local [rect-id :fills 0 :fill-color-ref-file])))
                   (t/is (= a (get-in local (into [label-id] (conj run-path :typography-ref-file))))))
                 (t/is (not-any? (comp #{:update-file-v2} first) @requests))))
             (t/is (not-any? (comp #{:update-file-library-sync-status} first) @requests))
             (t/is (not-any? (fn [[cmd params]]
                               (or (and (= :get-file cmd) (= a (:id params)))
                                   (and (= :get-linked-library cmd) (= a (:library-id params)))))
                             @requests))
             (when (not= :failed order)
               (t/is (nil? @failure)))
             (when (contains? #{:old-first :new-first :concurrent-sync} order)
               (let [linked (get-in @store [:files a])]
                 (t/is (= [link-id (:data library) 3 1 true (if (= :concurrent-sync order) local-sync synced) marked]
                          ((juxt :library-link-id :data :revn :vern :is-indirect :synced-at :deleted-at) linked))))))))
       (fn [cmd {:keys [id revn vern]}]
         (->> (case cmd
                :unlink-file-from-library (if (= :unconfirmed order) (rx/take 1 unlink-rpc) (rx/of nil))
                :link-file-to-library (rx/of [a])
                :get-file-libraries (let [first? (= 1 (swap! listed inc))]
                                      (rx/take 1 (if (= first? (not= :unconfirmed order)) unlink link)))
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

(t/deftest ^:async an-inventory-started-before-the-unlink-confirms-cannot-authorize-cleanup
  (await (check-indirect-route-during-unlink :unconfirmed)))

(t/deftest ^:async an-automatic-unlink-does-not-save-token-or-asset-cleanup
  (await (check-indirect-route-during-unlink :automatic)))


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
               #(assoc-in % [:files (:id library)] library)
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
  (let [file    (setup-file-with-pages)
        load-id (uuid/next)
        team-id (uuid/next)
        library (-> (setup-library)
                    (assoc :library-of (:id file) :library-link-id [load-id (uuid/next)]
                           :revn 0 :vern 0)
                    (vary-meta assoc ::dps/fresh-file-read true ::dps/direct-file-read true))
        store   (ths/setup-store file {:libraries [library]})
        updated (ctob/update-token (ctht/get-tokens-lib library) (cthi/id :library-set) (cthi/id :library-red)
                                   #(assoc % :value "#0000ff"))
        read    (rx/subject)
        calls   (atom [])]
    (try
      (await (use-library-tokens store library))
      (await (async/wait-for #(= "#00ff00" (page2-fill store :rect2))
                             "without the feature every page is set" {:max-ticks 200}))

      (await
       (mock/with-mocks*
         {cf/flags (conj cf/flags :file-catch-up)
          rp/cmd! (mock/stub
                   (fn [command params]
                     (case command
                       :get-file-changes (do (swap! calls conj params) (rx/observe-on :async read))
                       :get-file-object-thumbnails (rx/of {})
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (ptk/emit! store #(-> %
                               (assoc :workspace-load-id load-id)
                               (update :features conj "token-values/v1")
                               (dps/file-base-loaded library))
                    (dwntf/initialize team-id (:id file))
                    (ptk/data-event ::dws/message {:type :library-revision :topic team-id
                                                   :file-id (:id library) :revn 1 :vern 0}))
         (await (async/wait-for #(seq @calls) "the notice requests the library revision"))
         (t/is (= [{:file-id (:id library) :vern 0 :since 0}] @calls))
         (rx/push! read {:head 1 :through 1 :vern 0 :head-modified-at (ct/now)
                         :rows [{:id (uuid/next) :revn 1 :session-id (uuid/next)
                                 :changes [{:type :patch-data :set {:tokens-lib updated}}]}]})
         (await (async/wait-for #(= "#0000ff" (fill-color store))
                                "the current page is set" {:max-ticks 300}))

         (t/testing "a reader sees the other page set"
           (await (async/wait-for #(= "#0000ff" (page2-read-fill store :rect2))
                                  "the tokens are resolved again" {:max-ticks 300}))
           (t/is (= "#0000ff" (page2-read-fill store :rect2))))

         (t/is (= "#00ff00" (page2-fill store :rect2)) "the other pages wait")
         (t/is (= "#00ff00" (page2-fill store :main-root)) "their main components too")

         (ptk/emit! store
                    #(assoc % :current-page-id (cthi/id :page2))
                    (dwtc/check-page {:opening? true}))
         (await (async/wait-for #(= "#0000ff" (page2-fill store :rect2))
                                "opening the page sets it" {:max-ticks 300}))
         (t/is (= "#0000ff" (page2-fill store :rect2)))))
      (finally
        (rx/dispose! store)))))
