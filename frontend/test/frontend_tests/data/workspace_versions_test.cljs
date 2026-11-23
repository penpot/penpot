;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-versions-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.layout :as layout]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.versions :as versions]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.ui.workspace.sidebar.versions :as versions-ui]
   [app.util.timers :as tm]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]))

(t/deftest save-version-reveals-the-returned-entry
  (doseq [result [:created :promoted nil]]
    (t/testing (str "Snapshot result: " result)
      (let [file-id (uuid/next)
            id      (uuid/next)
            entry   {:id id :created-by "user" :profile-id (uuid/next) :label "Original name"}
            history (if (= result :promoted) [] [entry])
            requests (atom [])
            errors   (atom [])
            store    (ptk/store {:state {:current-file-id file-id
                                         :workspace-layout #{:layers}
                                         :workspace-versions {:filter (uuid/next)}}
                                 :on-error #(swap! errors conj %)})]
        (try
          (with-redefs [refs/persistence (atom {:status :saved})
                        layout/persist-layout-flags! (mock/stub identity)
                        rp/cmd! (mock/stub (fn [cmd params]
                                             (swap! requests conj [cmd params])
                                             (case cmd
                                               :create-file-snapshot (rx/of (if result
                                                                              (assoc entry :snapshot-result result)
                                                                              {:id id}))
                                               :get-file-snapshots (rx/of history))))]
            ;; The menu dispatches the same command with the History panel closed.
            (ptk/emit! store (versions/create-version))
            (let [{:keys [data editing filter reveal]} (:workspace-versions @store)]
              (t/is (empty? @errors))
              (t/is (= [:create-file-snapshot :get-file-snapshots] (mapv first @requests)))
              (t/is (= {:file-id file-id :reuse-existing true}
                       (select-keys (second (first @requests)) [:file-id :reuse-existing])))
              (t/is (contains? (:workspace-layout @store) :document-history))
              (t/is (nil? filter) "The author filter no longer hides the version")
              (t/is (= id reveal))
              (t/is (= [entry] data) "Show the original label and only one entry, even at the listing limit")
              (t/is (= id editing))
              (t/is (nil? (get-in @store [:workspace-global :preview-id])))))
          (finally (rx/dispose! store)))))))

(t/deftest saving-an-existing-version-refreshes-only-the-history-data
  (doseq [listed? [true false]]
    (t/testing (if listed? "Already in the list" "Absent from the capped list")
      (let [file-id   (uuid/next)
            entry     {:id (uuid/next) :created-by "user" :profile-id (uuid/next) :label "Original name"}
            other     {:id (uuid/next) :created-by "user" :profile-id (uuid/next) :label "Other version"}
            history   (cond-> [other] listed? (conj entry))
            prior     (cond-> {:filter (:profile-id other) :status :loading :data [other]}
                        listed? (assoc :editing (:id other)))
            requests  (atom [])
            store     (ptk/store {:state {:current-file-id file-id
                                          :workspace-load-id (uuid/next)
                                          :workspace-layout #{:layers}
                                          :workspace-versions prior}
                                  :on-error #(t/is false (str %))})]
        (try
          (with-redefs [refs/persistence (atom {:status :saved})
                        layout/persist-layout-flags! (mock/stub identity)
                        rp/cmd! (mock/stub (fn [cmd params]
                                             (swap! requests conj [cmd params])
                                             (case cmd
                                               :create-file-snapshot (rx/of (assoc entry :snapshot-result :existing))
                                               :get-file-snapshots (rx/of history))))]
            (ptk/emit! store (versions/create-version))
            (t/is (= [:create-file-snapshot :get-file-snapshots] (mapv first @requests)))
            (t/is (= {:file-id file-id} (second (peek @requests))))
            (t/is (= (assoc prior :status :loaded :data [other entry]) (:workspace-versions @store)))
            (t/is (= #{:layers} (:workspace-layout @store)))
            (t/is (nil? (get-in @store [:workspace-global :preview-id])))
            (t/is (= {:type :toast :level :info :content "workspace.versions.create-existing"}
                     (select-keys (:notification @store) [:type :level :content]))))
          (finally (rx/dispose! store)))))))

(t/deftest reuse-confirmation-yields-to-a-visible-rejection-or-repair
  (doseq [[tag level scenario] [[:persistence-rejected :warning :visible]
                                [:persistence-rejected-other-file :warning :visible]
                                [:persistence-rejected-kept :warning :visible]
                                [:file-repaired :info :visible]
                                [:file-repaired-rejected :warning :visible]
                                [:persistence-rejected :warning :dismissed]
                                [:persistence-rejected :warning :hidden]
                                [:unrelated :warning :unrelated]]]
    (t/testing (str tag " " scenario)
      (let [entry    {:id (uuid/next) :created-by "user" :profile-id (uuid/next) :label "Original name"}
            response (rx/subject)
            notice   {:tag tag :level level :content "Previous notice" :type :toast :timeout nil}
            store    (ptk/store {:state {:current-file-id (uuid/next) :workspace-load-id (uuid/next)}
                                 :on-error #(t/is false (str %))})]
        (try
          (with-redefs [refs/persistence (atom {:status :saved})
                        rp/cmd! (mock/stub (fn [cmd _]
                                             (case cmd
                                               :create-file-snapshot (rx/of (assoc entry :snapshot-result :existing))
                                               :get-file-snapshots (rx/take 1 response))))]
            (when (= :dismissed scenario)
              (ptk/emit! store (ntf/show notice)))
            (ptk/emit! store (versions/create-version))
            (ptk/emit! store (case scenario
                               :dismissed (ntf/hide :tag tag)
                               :hidden #(assoc % :notification (assoc notice :status :hide))
                               (ntf/show notice)))
            (rx/push! response [entry])
            (t/is (= [entry] (get-in @store [:workspace-versions :data])))
            (if (= :visible scenario)
              (t/is (= (assoc notice :status :visible) (:notification @store)))
              (t/is (= {:type :toast :level :info :content "workspace.versions.create-existing"}
                       (select-keys (:notification @store) [:type :level :content])))))
          (finally (rx/dispose! store)))))))

(t/deftest reopening-the-same-file-discards-the-previous-version-refresh
  (let [file-id  (uuid/next)
        team-id  (uuid/next)
        load-id  (uuid/next)
        entry    {:id (uuid/next) :created-by "user" :profile-id (uuid/next) :label "Original name"}
        response (rx/subject)
        requests (atom [])
        store    (ptk/store {:state {:current-file-id file-id
                                     :workspace-load-id load-id
                                     :workspace-layout #{:layers}}
                             :on-error #(t/is false (str %))})]
    (try
      (with-redefs [refs/persistence (atom {:status :saved})
                    layout/persist-layout-flags! (mock/stub identity)
                    rp/cmd! (mock/stub (fn [cmd _]
                                         (swap! requests conj cmd)
                                         (case cmd
                                           :create-file-snapshot (rx/of (assoc entry :snapshot-result :existing))
                                           :get-file-snapshots (rx/take 1 response))))]
        (ptk/emit! store (versions/create-version))
        (t/is (= [:create-file-snapshot :get-file-snapshots] @requests))
        (t/is (nil? (:notification @store)) "Wait for the list to refresh before showing the notice")
        (ptk/emit! store #(ptk/update (dw/initialize-workspace team-id file-id) %))
        (t/is (= file-id (:current-file-id @store)))
        (t/is (not= load-id (:workspace-load-id @store)))
        (let [before (select-keys @store [:workspace-versions :workspace-layout :notification])]
          (rx/push! response [entry])
          (t/is (= before (select-keys @store [:workspace-versions :workspace-layout :notification])))))
      (finally (rx/dispose! store)))))

(t/deftest snapshot-conflicts-warn-the-editor-and-reject-the-plugin
  (doseq [[code notice-key] [[:snapshot-version-conflict "workspace.versions.create-conflict"]
                             [:snapshot-reload-required "workspace.versions.create-reload-required"]]
          type [:validation :restriction]]
    (t/testing (name code)
      (let [file-id  (uuid/next)
            rejected (atom nil)
            resolved (atom [])
            requests (atom [])
            store    (ptk/store {:state {:current-file-id file-id :workspace-layout #{:layers}}
                                 :on-error #(t/is false (str %))})]
        (try
          (with-redefs [refs/persistence (atom {:status :saved})
                        rp/cmd! (mock/stub (fn [cmd _]
                                             (swap! requests conj cmd)
                                             (rp/handle-response
                                              {:status 409 :body {:type type :code code}})))]
            (ptk/emit! store
                       (versions/create-version)
                       (versions/create-version-from-plugins file-id "Version" #(swap! resolved conj %) #(reset! rejected %)))
            (t/is (= [:create-file-snapshot :create-file-snapshot] @requests))
            (t/is (= notice-key (get-in @store [:notification :content])))
            (t/is (= :warning (get-in @store [:notification :level])))
            (t/is (= #{:layers} (:workspace-layout @store)))
            (t/is (nil? (:workspace-versions @store)))
            (t/is (nil? (get-in @store [:workspace-global :persistence-lock])))
            (t/is (empty? @resolved))
            (t/is (= {:type type :code code :status 409}
                     (select-keys (ex-data @rejected) [:type :code :status]))))
          (finally (rx/dispose! store)))))))

(t/deftest plugin-save-version-uses-the-returned-metadata
  (doseq [result [:existing :created :promoted nil]]
    (t/testing (str "Snapshot result: " result)
      (let [file-id  (uuid/next)
            id       (uuid/next)
            snapshot {:id id :label "Original name" :profile-id (uuid/next)
                      :created-at (ct/now) :created-by "user"}
            requests (atom [])
            resolved (atom [])
            rejected (atom [])
            event    (versions/create-version-from-plugins
                      file-id "Requested name" #(swap! resolved conj %) #(swap! rejected conj %))]
        (with-redefs [refs/persistence (atom {:status :saved})
                      rp/cmd! (mock/stub
                               (fn [cmd params]
                                 (swap! requests conj [cmd params])
                                 (case cmd
                                   :create-file-snapshot (rx/of (if result
                                                                  (assoc snapshot :snapshot-result result)
                                                                  {:id id}))
                                   :get-file-snapshots (rx/of (if result [] [snapshot])))))]
          (->> (ptk/watch event {:current-file-id file-id} (rx/empty))
               (rx/subs! (fn [_])))
          (t/is (empty? @rejected))
          (t/is (= [snapshot] @resolved)
                "The proxy gets the same ID, name and author even if omitted from the listing")
          (t/is (= (cond-> [[:create-file-snapshot {:file-id file-id
                                                    :label "Requested name"
                                                    :reuse-existing true}]]
                     (nil? result) (conj [:get-file-snapshots {:file-id file-id}]))
                   @requests)))))))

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

(defn- stored-days
  [flags team profile]
  (with-redefs [cf/flags flags]
    (#'versions-ui/get-versions-stored-days team profile)))

(def ^:private admin-console-flags
  (conj cf/flags :admin-console))

(def ^:private no-admin-console-flags
  (disj cf/flags :admin-console))

(t/deftest an-active-nitrate-license-keeps-ninety-days
  (t/is (= 90 (stored-days admin-console-flags
                           {:subscription {:type "unlimited" :status "active"}}
                           {:subscription {:type "nitrate" :status "active"}}))))

(t/deftest an-active-enterprise-license-keeps-ninety-days
  (t/is (= 90 (stored-days admin-console-flags
                           {:subscription {:type "unlimited" :status "active"}}
                           {:subscription {:type "enterprise" :status "active"}}))))

(t/deftest a-canceled-license-leaves-the-team-plan-in-charge
  (t/is (= 30 (stored-days admin-console-flags
                           {:subscription {:type "unlimited" :status "active"}}
                           {:subscription {:type "nitrate" :status "canceled"}}))))

(t/deftest a-license-without-the-admin-console-does-not-count
  (t/is (= 30 (stored-days no-admin-console-flags
                           {:subscription {:type "unlimited" :status "active"}}
                           {:subscription {:type "nitrate" :status "active"}}))))

(t/deftest an-unlimited-team-keeps-thirty-days
  (t/is (= 30 (stored-days no-admin-console-flags
                           {:subscription {:type "unlimited" :status "active"}}
                           {:subscription {:type "professional" :status "active"}}))))

(t/deftest an-enterprise-team-keeps-ninety-days
  (t/is (= 90 (stored-days no-admin-console-flags
                           {:subscription {:type "enterprise" :status "active"}}
                           {:subscription {:type "professional" :status "active"}}))))

(t/deftest a-professional-team-keeps-seven-days
  (t/is (= 7 (stored-days no-admin-console-flags
                          {:subscription {:type "professional" :status "active"}}
                          {:subscription {:type "professional" :status "active"}}))))

(t/deftest a-team-without-a-plan-keeps-seven-days
  (t/is (= 7 (stored-days no-admin-console-flags
                          {:subscription {:type nil :status "active"}}
                          {:subscription {:type "professional" :status "active"}}))))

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

;; Scenario: opening a menu in the History panel closes the one that
;; was open, and the open and close events can arrive in either order.
;; Proves: closing a menu that is no longer the open one leaves the open
;; menu recorded, so the panel still leaves the next Escape to it.
(t/deftest closing-a-menu-keeps-the-menu-opened-after-it
  (let [menu-a (uuid/next)
        menu-b (uuid/next)
        open-a (ptk/update (versions/open-menu menu-a) {})]
    (t/is (= menu-a (get-in open-a [:workspace-versions :menu])))

    (t/testing "the close of the previous menu arrives last"
      (let [state (->> open-a
                       (ptk/update (versions/open-menu menu-b))
                       (ptk/update (versions/close-menu menu-a)))]
        (t/is (= menu-b (get-in state [:workspace-versions :menu])))))

    (t/testing "the close of the previous menu arrives first"
      (let [state (->> open-a
                       (ptk/update (versions/close-menu menu-a))
                       (ptk/update (versions/open-menu menu-b)))]
        (t/is (= menu-b (get-in state [:workspace-versions :menu])))))

    (t/testing "closing the open menu clears it"
      (let [state (ptk/update (versions/close-menu menu-a) open-a)]
        (t/is (nil? (get-in state [:workspace-versions :menu])))))))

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
              opening    {:current-file-id file-id :workspace-load-id (uuid/next)}
              backup     {:id file-id :revn 10}
              snapshot   {:id file-id :revn 5}
              rejected   (atom [])
              resolved   (atom [])
              requests   (atom [])
              initialized (atom [])
              at-reject  (atom nil)
              store      (ptk/store {:state (cond-> (assoc opening
                                                           :current-page-id (uuid/next)
                                                           :files {file-id backup})
                                              preview?
                                              (assoc :files {file-id snapshot}
                                                     :workspace-global {:read-only? true :preview-id version-id}
                                                     :workspace-versions {:backup backup
                                                                          :preview {:opening opening
                                                                                    :phase :preview
                                                                                    :token (uuid/next)}}))
                                     :on-error #(swap! rejected conj %)})
              reject     (fn [cause]
                           (reset! at-reject
                                   {:file (get-in @store [:files file-id])
                                    :preview-id (get-in @store [:workspace-global :preview-id])})
                           (swap! rejected conj cause))
              plugin-event (versions/restore-version-from-plugin
                            file-id version-id #(swap! resolved conj %) reject)]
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
              (if (= operation :ui)
                (do
                  (ptk/emit! store (versions/enter-restore version-id))
                  (ptk/emit! store (versions/confirm-restore (:token (versions/get-version-controls @store)))))
                (ptk/emit! store plugin-event))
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
        opening {:current-file-id file-id :workspace-load-id (uuid/next)}
        token   (uuid/next)
        event   (#'versions/initialize-version opening token)
        state   (ptk/update event
                            (assoc opening
                                   :current-team-id (uuid/next)
                                   :current-page-id (uuid/next)
                                   :workspace-global {:read-only? true :preview-id (uuid/next)}
                                   :workspace-versions {:backup {:id file-id}
                                                        :restore {:opening opening
                                                                  :phase :restoring
                                                                  :token token}}))
        stream  (rx/subject)
        events  (atom [])
        cleanup #(filter (ptk/type? ::versions/clear-preview-state) @events)
        sub     (->> (ptk/watch event state stream)
                     (rx/subs! #(swap! events conj %)))]
    (try
      (t/is (= :loading (:phase (versions/get-version-controls state))))
      (t/is (empty? (cleanup)))
      (rx/push! stream (ptk/data-event ::dw/bundle-fetched {:file-id (uuid/next)}))
      (t/is (empty? (cleanup)) "A different file cannot complete this restore")
      (rx/push! stream (ptk/data-event ::dw/bundle-fetched {:file-id file-id}))
      (t/is (= 1 (count (cleanup))))
      (let [result (ptk/update (first (cleanup)) state)]
        (t/is (nil? (get-in result [:workspace-global :read-only?])))
        (t/is (nil? (get-in result [:workspace-global :preview-id])))
        (t/is (nil? (get-in result [:workspace-versions :backup]))))
      (finally
        (rx/dispose! sub)))))

(t/deftest leaving-the-workspace-cancels-the-pending-restore-wait
  (let [file-id (uuid/next)
        team-id (uuid/next)
        page-id (uuid/next)
        other   (uuid/next)
        opening {:current-file-id file-id :workspace-load-id (uuid/next)}
        state   (assoc opening :current-team-id team-id :current-page-id page-id)
        stream  (rx/subject)
        events  (atom [])
        ended   (atom false)
        sub     (->> (ptk/watch (#'versions/initialize-version opening nil) state stream)
                     (rx/subs! #(swap! events conj %) nil #(reset! ended true)))]
    (try
      (t/is (not @ended))
      (rx/push! stream (dw/finalize-workspace team-id file-id))
      (t/is @ended "The wait must stop without another bundle")
      (rx/push! stream (ptk/data-event ::dw/bundle-fetched {:file-id other}))
      (rx/push! stream (ptk/data-event ::dw/bundle-fetched {:file-id file-id}))
      (t/is (= [::dw/initialize-file] (mapv ptk/type @events)))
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
