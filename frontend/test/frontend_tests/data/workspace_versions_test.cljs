;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-versions-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.versions :as versions]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.ui.workspace.sidebar.versions :as versions-ui]
   [app.util.timers :as tm]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/deftest version-creation-rejects-save-failure-and-timeout
  (doseq [failure [:error :timeout]
          operation [:create :plugin-create]]
    (t/testing (str operation " after " failure)
      (let [file-id  (uuid/next)
            resolved (atom [])
            rejected (atom [])
            emitted  (atom [])
            requests (atom [])
            state    {:current-file-id file-id}
            event    (case operation
                       :create (versions/create-version)
                       :plugin-create (versions/create-version-from-plugins
                                       file-id "Version"
                                       #(swap! resolved conj %) #(swap! rejected conj %)))]
        (with-redefs [refs/persistence (atom {:status (if (= failure :error) :error :saving)
                                              :error {:type :persistence :code :save-permission-denied}})
                      rp/cmd! (mock/stub (fn [cmd _]
                                           (swap! requests conj cmd)
                                           (rx/of nil)))
                      rx/timeout (mock/stub (fn [_ fallback source]
                                              (if (= failure :timeout) fallback source)))]
          (->> (ptk/watch event state (rx/empty))
               (rx/subs! #(swap! emitted conj %) #(swap! rejected conj %)))
          (t/is (empty? @requests) "Do not create a version without saving")
          (t/is (empty? @resolved) "Do not resolve the plugin promise on failure")
          (if (= operation :create)
            ;; The save failure is reported on its own; the user is told
            ;; why the version is missing instead
            (let [notice (some #(when (= ::ntf/show (ptk/type %))
                                  (:notification (ptk/update % {})))
                               @emitted)]
              (t/is (empty? @rejected))
              (t/is (= "workspace.versions.create-failed-unsaved" (:content notice)))
              (t/is (= :warning (:level notice))))
            (do
              (t/is (= 1 (count @rejected)))
              (t/is (= (if (= failure :error) :save-permission-denied :save-timeout)
                       (:code (ex-data (first @rejected))))))))))))

(t/deftest repair-snapshots-are-told-apart-from-autosaves
  (t/is (versions/repair-snapshot? {:label "internal/repair/5" :created-by "system"}))
  (t/is (not (versions/repair-snapshot? {:label "internal/snapshot/20" :created-by "system"})))
  (t/is (not (versions/repair-snapshot? {:label "My version" :created-by "user"})))
  (t/is (not (versions/repair-snapshot? {:created-by "user"}))))

(defn- collect-version-events
  [event state]
  (js/Promise.
   (fn [resolve reject]
     (->> (ptk/watch event state (rx/empty))
          (rx/reduce conj [])
          (rx/subs! resolve reject)))))

(t/deftest ^:async other-snapshot-errors-still-propagate
  (let [state {:current-file-id (uuid/next)}
        cause (ex-info "Server error" {:type :server-error})]
    (await
     (mock/with-mocks*
       {refs/persistence (atom {:status :saved})
        rp/cmd! (mock/stub (fn [_ _] (rx/observe-on :async (rx/throw cause))))}
       (try
         (await (collect-version-events (versions/create-version) state))
         (t/is false "Unexpected snapshot errors must not be swallowed")
         (catch :default error
           (t/is (identical? cause error))))))))

(def ^:private paused-history-error
  (ex-info "File history is paused" {:type :restriction :code :file-history-paused}))

(defn- paused-history-rpc
  [expected-command]
  (mock/stub
   (fn [command _]
     (t/is (= expected-command command))
     (rx/observe-on :async (rx/throw paused-history-error)))))

(defn- ^:async check-paused-history-mutation
  [event command state]
  (await
   (mock/with-mocks*
     {rp/cmd! (paused-history-rpc command)}
     (let [events  (await (collect-version-events event state))
           notices (filter (ptk/type? ::ntf/show) events)]
       (t/is (= [{:level :warning :content "workspace.versions.temporarily-unavailable"}]
                (mapv #(-> (ptk/update % {}) :notification (select-keys [:level :content])) notices)))
       (t/is (not-any? (ptk/type? ::versions/fetch-versions) events))))))

(t/deftest ^:async paused-history-warns-when-renaming-a-version
  (await (check-paused-history-mutation (versions/rename-version (uuid/next) "New name")
                                        :update-file-snapshot
                                        {:current-file-id (uuid/next)})))

(t/deftest ^:async paused-history-warns-when-pinning-a-version
  (let [id (uuid/next)]
    (await (check-paused-history-mutation (versions/pin-version id)
                                          :update-file-snapshot
                                          {:current-file-id (uuid/next)
                                           :workspace-versions {:data [{:id id :created-at (ct/now)}]}}))))

(t/deftest ^:async paused-history-warns-when-deleting-a-version
  (await (check-paused-history-mutation (versions/delete-version (uuid/next))
                                        :delete-file-snapshot
                                        {:current-file-id (uuid/next)})))

(t/deftest ^:async paused-history-warns-when-locking-a-version
  (await (check-paused-history-mutation (versions/lock-version (uuid/next))
                                        :lock-file-snapshot
                                        {:current-file-id (uuid/next)})))

(t/deftest ^:async paused-history-warns-when-unlocking-a-version
  (await (check-paused-history-mutation (versions/unlock-version (uuid/next))
                                        :unlock-file-snapshot
                                        {:current-file-id (uuid/next)})))

(t/deftest ^:async paused-history-warns-when-creating-a-version
  (let [state   {:current-file-id (uuid/next)}
        emitted (atom [])
        error   (atom nil)]
    (await
     (mock/with-mocks*
       {refs/persistence (atom {:status :saved})
        rp/cmd! (paused-history-rpc :create-file-snapshot)}
       (await (async/observe (ptk/watch (versions/create-version) state (rx/empty))
                             :on-next #(swap! emitted conj %)
                             :on-error #(reset! error %)))
       (let [events  (group-by ptk/type @emitted)
             notices (map #(-> (ptk/update % {}) :notification (select-keys [:level :content]))
                          (::ntf/show events))]
         (t/is (= [{:level :warning :content "workspace.versions.temporarily-unavailable"}] notices))
         (t/is (nil? @error))
         (t/is (not (contains? events ::versions/update-versions-state)))
         (t/is (not (contains? events ::versions/fetch-versions))))))))

(t/deftest ^:async paused-history-restore-returns-to-the-live-file-and-warns
  (let [file-id    (uuid/next)
        version-id (uuid/next)
        live-file  {:id file-id :revn 10}
        snapshot   {:id file-id :revn 5}
        error      (atom nil)
        store      (ptk/store {:state {:current-file-id file-id
                                       :current-page-id (uuid/next)
                                       :workspace-layout #{:document-history}
                                       :files {file-id snapshot}
                                       :workspace-global {:read-only? true :preview-id version-id}
                                       :workspace-versions {:backup live-file}}
                               :on-error #(reset! error %)})]
    (try
      (await
       (mock/with-mocks*
         {refs/persistence (atom {:status :saved})
          rp/cmd! (paused-history-rpc :restore-file-snapshot)
          dwpg/initialize-page (mock/stub (fn [_ _] identity))}
         (ptk/emit! store (versions/enter-restore version-id))
         (await (async/wait-for #(= :restore-dialog (get-in @store [:notification :tag]))
                                "the restore confirmation"))
         (let [accept (get-in @store [:notification :accept :callback])]
           (accept))
         (await (async/wait-for #(or @error (= :warning (get-in @store [:notification :level])))
                                "a result from the restore request"))
         (let [{:keys [notification workspace-global workspace-versions files]} @store]
           (t/is (= {:level :warning :type :toast :content "workspace.versions.temporarily-unavailable"}
                    (select-keys notification [:level :type :content])))
           (t/is (nil? @error))
           (t/is (= live-file (get files file-id)))
           (t/is (not (:read-only? workspace-global)))
           (t/is (nil? (:preview-id workspace-global)))
           (t/is (nil? (:backup workspace-versions))))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async paused-history-rejects-plugin-version-creation
  (let [file-id  (uuid/next)
        resolved (atom [])
        rejected (atom [])
        event    (versions/create-version-from-plugins
                  file-id "Version" #(swap! resolved conj %) #(swap! rejected conj %))]
    (await
     (mock/with-mocks*
       {refs/persistence (atom {:status :saved})
        rp/cmd! (paused-history-rpc :create-file-snapshot)}
       (let [events (await (collect-version-events event {:current-file-id file-id}))]
         (t/is (= [paused-history-error] @rejected))
         (t/is (empty? @resolved))
         (t/is (not-any? (ptk/type? ::ntf/show) events)))))))

(t/deftest ^:async paused-history-rejects-plugin-version-restore
  (let [file-id  (uuid/next)
        resolved (atom [])
        rejected (atom [])
        event    (versions/restore-version-from-plugin
                  file-id (uuid/next) #(swap! resolved conj %) #(swap! rejected conj %))]
    (await
     (mock/with-mocks*
       {refs/persistence (atom {:status :saved})
        rp/cmd! (paused-history-rpc :restore-file-snapshot)}
       (let [events (await (collect-version-events event {:current-file-id file-id}))]
         (t/is (= [paused-history-error] @rejected))
         (t/is (empty? @resolved))
         (t/is (not-any? (ptk/type? ::ntf/show) events)))))))

;; Scenario: on one day the backend kept two autosaves and the copy from
;; before a repair. Proves: the history shows the repair copy as its own
;; entry, above the day's autosaves, so it can be found by its label.
(t/deftest the-history-lists-the-copy-before-a-repair-apart
  (let [at      (fn [hh] (ct/inst (str "2026-11-03T" hh ":00:00Z")))
        data    [{:id (uuid/next) :created-by "system" :label "internal/snapshot/0" :created-at (at "10")}
                 {:id (uuid/next) :created-by "system" :label "internal/repair/5" :created-at (at "11")}
                 {:id (uuid/next) :created-by "system" :label "internal/snapshot/20" :created-at (at "12")}]
        entries (#'versions-ui/group-snapshots data)]
    (t/is (= [:repair :autosave] (mapv :kind entries)))
    (t/is (= [["internal/repair/5"] ["internal/snapshot/0" "internal/snapshot/20"]]
             (mapv #(mapv :label (:snapshots %)) entries)))))

(t/deftest leaving-the-workspace-clears-the-preview-flags
  (let [team-id  (uuid/next)
        file-id  (uuid/next)
        other-id (uuid/next)
        output   (atom [])
        state    (-> {:current-file-id file-id
                      :current-team-id team-id
                      :permissions {:can-edit true}
                      :files {file-id {:id file-id :revn 0 :vern 0}}
                      :workspace-global {:read-only? true :preview-id (uuid/next)}}
                     (as-> $ (ptk/update (dw/finalize-workspace team-id file-id) $))
                     (assoc :current-file-id other-id)
                     (assoc-in [:files other-id] {:id other-id :revn 0 :vern 0}))]
    (t/is (nil? (get-in state [:workspace-global :preview-id])))
    (when-let [result (ptk/watch (dch/commit-changes {:redo-changes [] :undo-changes []})
                                 state (rx/empty))]
      (->> result (rx/subs! #(swap! output conj %))))
    (t/is (= 1 (count @output))
          "Editing must work again on the next file opened in the tab")))

(t/deftest strict-persistence-wait-rejects-a-real-timeout
  (t/async done
    (mock/with-mocks
      {refs/persistence (atom {:status :saving})}
      (fn [finish]
        (->> (dps/wait-persisted-or-error 0)
             (rx/subs! (fn [_]
                         (t/is false "The stalled save must not succeed")
                         (finish))
                       (fn [cause]
                         (t/is (= :save-timeout (:code (ex-data cause))))
                         (finish)))))
      done)))

(t/deftest strict-persistence-wait-observes-a-later-failure
  (let [pstate   (atom {:status :saving})
        rejected (atom [])
        resolved (atom [])]
    (with-redefs [refs/persistence pstate]
      (let [subscription (->> (dps/wait-persisted-or-error)
                              (rx/subs! #(swap! resolved conj %) #(swap! rejected conj %)))]
        (try
          (reset! pstate {:status :error :error {:code :missing-commit}})
          (t/is (empty? @resolved))
          (t/is (= :missing-commit (:code (ex-data (first @rejected)))))
          (finally
            (rx/dispose! subscription)))))))

(t/deftest failed-restore-returns-to-the-live-file-before-reporting
  ;; The plugin promise is rejected on a later tick, so every assertion about
  ;; the rejection runs once the event loop has drained.
  (t/async done
    (let [deferred (atom [])]
      (doseq [operation [:ui :plugin]
              failure [:saving :timeout :restore]
              preview? [true false]]
        (let [label      (str operation " after " failure ", preview=" preview?)
              file-id    (uuid/next)
              version-id (uuid/next)
              backup     {:id file-id :revn 10}
              snapshot   {:id file-id :revn 5}
              rejected   (atom [])
              resolved   (atom [])
              requests   (atom [])
              initialized (atom [])
              at-reject  (atom nil)
              store      (ptk/store {:state (cond-> {:current-file-id file-id
                                                     :files {file-id backup}}
                                              preview?
                                              (assoc :files {file-id snapshot}
                                                     :workspace-global {:read-only? true :preview-id version-id}
                                                     :workspace-versions {:backup backup}))
                                     :on-error #(swap! rejected conj %)})
              reject     (fn [cause]
                           (reset! at-reject
                                   {:file (get-in @store [:files file-id])
                                    :preview-id (get-in @store [:workspace-global :preview-id])})
                           (swap! rejected conj cause))
              event      (if (= operation :ui)
                           (#'versions/restore-version version-id)
                           (versions/restore-version-from-plugin
                            file-id version-id #(swap! resolved conj %) reject))]
          (t/testing label
            (with-redefs [refs/persistence (atom {:status (case failure
                                                            :saving :error :timeout :saving :saved)})
                          rp/cmd! (mock/stub (fn [cmd _]
                                               (swap! requests conj cmd)
                                               (rx/throw (ex-info "Restore failed" {:type :internal}))))
                          rx/timeout (mock/stub (fn [_ fallback source]
                                                  (if (= failure :timeout) fallback source)))
                          dwpg/initialize-page (mock/stub
                                                (fn [_ _]
                                                  (fn [state]
                                                    (swap! initialized conj (get-in state [:files file-id]))
                                                    state)))]
              (ptk/emit! store event)
              (t/is (empty? @resolved))
              (t/is (= (if (= failure :restore) [:restore-file-snapshot] []) @requests)
                    "Do not restore a version without saving")
              (t/is (= backup (get-in @store [:files file-id])))
              (t/is (nil? (get-in @store [:workspace-global :read-only?])))
              (t/is (nil? (get-in @store [:workspace-global :preview-id])))
              (t/is (nil? (get-in @store [:workspace-versions :backup])))
              (t/is (= (if preview? [backup] []) @initialized))))
          (swap! deferred conj
                 (fn []
                   (t/testing label
                     (t/is (= 1 (count @rejected)))
                     (when (= operation :plugin)
                       (t/is (= {:file backup :preview-id nil} @at-reject)
                             "The live file is back before the plugin promise rejects")))
                   (rx/dispose! store)))))
      (tm/schedule 50 (fn []
                        (doseq [check @deferred] (check))
                        (done))))))

(t/deftest successful-restore-clears-preview-only-after-loading
  (let [file-id (uuid/next)
        state   {:current-file-id file-id
                 :current-team-id (uuid/next)
                 :current-page-id (uuid/next)
                 :workspace-global {:read-only? true :preview-id (uuid/next)}
                 :workspace-versions {:backup {:id file-id}}}
        stream  (rx/subject)
        events  (atom [])
        cleanup #(filter (ptk/type? ::versions/clear-preview-state) @events)
        sub     (->> (ptk/watch (#'versions/initialize-version) state stream)
                     (rx/subs! #(swap! events conj %)))]
    (try
      (t/is (empty? (cleanup)))
      (rx/push! stream (ptk/data-event ::dw/bundle-fetched nil))
      (t/is (= 1 (count (cleanup))))
      (let [result (ptk/update (first (cleanup)) state)]
        (t/is (nil? (get-in result [:workspace-global :read-only?])))
        (t/is (nil? (get-in result [:workspace-global :preview-id])))
        (t/is (nil? (get-in result [:workspace-versions :backup]))))
      (finally
        (rx/dispose! sub)))))

;; The snapshot RPC commands require the `file-id` (they use it to prune the
;; partitions of `file_change`), so every workspace version event sends the
;; one of the file that is open.

(defn- version-event-request
  "Run a workspace version event with `file-id` open and `version-id` in the
  history, and return the `[command params]` of the RPC request it sends."
  [file-id version-id event]
  (let [requests (atom [])
        state    {:current-file-id file-id
                  :workspace-versions {:data [{:id version-id
                                               :created-at (ct/now)
                                               :created-by "system"}]}}]
    (mock/with-mocks*
      {rp/cmd! (mock/stub (fn [cmd params]
                            (swap! requests conj [cmd params])
                            (rx/of true)))}
      (->> (ptk/watch event state (rx/empty))
           (rx/subs! (fn [_])))
      (first @requests))))

(t/deftest ^:async renaming-a-version-sends-the-current-file-id
  (let [file-id      (uuid/next)
        version-id   (uuid/next)
        [cmd params] (await (version-event-request
                             file-id version-id
                             (versions/rename-version version-id "name")))]
    (t/is (= :update-file-snapshot cmd))
    (t/is (= version-id (:id params)))
    (t/is (= file-id (:file-id params)))))

(t/deftest ^:async deleting-a-version-sends-the-current-file-id
  (let [file-id      (uuid/next)
        version-id   (uuid/next)
        [cmd params] (await (version-event-request
                             file-id version-id
                             (versions/delete-version version-id)))]
    (t/is (= :delete-file-snapshot cmd))
    (t/is (= version-id (:id params)))
    (t/is (= file-id (:file-id params)))))

(t/deftest ^:async locking-a-version-sends-the-current-file-id
  (let [file-id      (uuid/next)
        version-id   (uuid/next)
        [cmd params] (await (version-event-request
                             file-id version-id
                             (versions/lock-version version-id)))]
    (t/is (= :lock-file-snapshot cmd))
    (t/is (= version-id (:id params)))
    (t/is (= file-id (:file-id params)))))

(t/deftest ^:async unlocking-a-version-sends-the-current-file-id
  (let [file-id      (uuid/next)
        version-id   (uuid/next)
        [cmd params] (await (version-event-request
                             file-id version-id
                             (versions/unlock-version version-id)))]
    (t/is (= :unlock-file-snapshot cmd))
    (t/is (= version-id (:id params)))
    (t/is (= file-id (:file-id params)))))

(t/deftest ^:async pinning-a-version-sends-the-current-file-id
  (let [file-id      (uuid/next)
        version-id   (uuid/next)
        [cmd params] (await (version-event-request
                             file-id version-id
                             (versions/pin-version version-id)))]
    (t/is (= :update-file-snapshot cmd))
    (t/is (= version-id (:id params)))
    (t/is (= file-id (:file-id params)))))
