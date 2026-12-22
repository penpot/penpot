;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-versions-test
  (:require
   [app.common.files.changes-builder :as pcb]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.time :as ct]
   [app.common.types.text :as txt]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.lock :as plk]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.fix-deleted-fonts :as fdf]
   [app.main.data.workspace.layout :as layout]
   [app.main.data.workspace.pages :as dwpg]
   [app.main.data.workspace.reflow :as wrf]
   [app.main.data.workspace.selection :as dws]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.texts :as dwtx]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.data.workspace.transforms :as dwt]
   [app.main.data.workspace.undo :as dwu]
   [app.main.data.workspace.versions :as versions]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.workspace.sidebar.versions :as versions-ui]
   [app.main.worker :as mw]
   [app.util.timers :as tm]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [frontend-tests.tokens.helpers.state :as tohs]
   [okulary.core :as l]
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
              (t/is (= file-id (:file-id (second (first @requests)))))
              (t/is (= #{:file-id :label} (set (keys (second (first @requests))))))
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
              (t/is (= (assoc notice :status :visible) (dissoc (:notification @store) ::ntf/id)))
              (t/is (= {:type :toast :level :info :content "workspace.versions.create-existing"}
                       (select-keys (:notification @store) [:type :level :content])))))
          (finally (rx/dispose! store)))))))

(t/deftest reuse-confirmation-yields-to-a-repair-that-is-not-the-last-toast
  (let [entry {:id (uuid/next) :created-by "user" :profile-id (uuid/next) :label "Version"}
        store (ptk/store {:state {:current-file-id (uuid/next)
                                  :workspace-load-id (uuid/next)
                                  :route {:data {:name :workspace}}}
                          :on-error #(t/is false (str %))})]
    (try
      (with-redefs [refs/persistence (atom {:status :saved})
                    rp/cmd! (mock/stub (fn [cmd _]
                                         (case cmd
                                           :create-file-snapshot (rx/of (assoc entry :snapshot-result :existing))
                                           :get-file-snapshots (rx/of [entry]))))]
        (ptk/emit! store (ntf/show {:type :toast :tag :file-repaired :content "Repair"})
                   (ntf/info "Unrelated information")
                   (versions/create-version))
        (t/is (= [entry] (get-in @store [:workspace-versions :data])))
        (t/is (= ["Repair" "Unrelated information"]
                 (mapv :content (ntf/get-notifications @store)))))
      (finally
        (rx/dispose! store)))))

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
  (let [file-id  (uuid/next)
        rejected (atom nil)
        resolved (atom [])
        requests (atom [])
        conflict {:type :validation :code :snapshot-version-conflict}
        store    (ptk/store {:state {:current-file-id file-id :workspace-layout #{:layers}}
                             :on-error #(t/is false (str %))})]
    (try
      (with-redefs [refs/persistence (atom {:status :saved})
                    rp/cmd! (mock/stub (fn [cmd _]
                                         (swap! requests conj cmd)
                                         (rp/handle-response {:status 409 :body conflict})))]
        (ptk/emit! store
                   (versions/create-version)
                   (versions/create-version-from-plugins file-id "Version"
                                                         (constantly nil) #(swap! resolved conj %) #(reset! rejected %)))
        (t/is (= [:create-file-snapshot :create-file-snapshot] @requests))
        (t/is (= "workspace.versions.create-conflict" (get-in @store [:notification :content])))
        (t/is (= :warning (get-in @store [:notification :level])))
        (t/is (= #{:layers} (:workspace-layout @store)))
        (t/is (nil? (:workspace-versions @store)))
        (t/is (nil? (get-in @store [:workspace-global :persistence-lock])))
        (t/is (empty? @resolved))
        (t/is (= (assoc conflict :status 409)
                 (select-keys (ex-data @rejected) [:type :code :status]))))
      (finally (rx/dispose! store)))))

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
                      file-id "Requested name" (constantly nil) #(swap! resolved conj %) #(swap! rejected conj %))]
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
                                                    :label "Requested name"}]]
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
                                       file-id "Version" (constantly nil)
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

(t/deftest failed-plugin-restore-returns-to-the-live-file-before-reporting
  ;; The plugin promise is rejected on a later tick, so every assertion about
  ;; the rejection runs once the event loop has drained.
  (t/async done
    (let [deferred (atom [])]
      (doseq [failure [:saving :timeout :restore]
              preview? [true false]]
        (let [label      (str "Plugin after " failure ", preview=" preview?)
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
                                                     :current-page-id (uuid/next)
                                                     :files {file-id backup}}
                                              preview?
                                              (assoc :files {file-id snapshot}
                                                     :workspace-global {:read-only? true :preview-id version-id}
                                                     :workspace-versions
                                                     {:backup backup
                                                      :preview {:opening {:current-file-id file-id}
                                                                :token version-id}}))
                                     :on-error #(swap! rejected conj %)})
              reject     (fn [cause]
                           (reset! at-reject
                                   {:file (get-in @store [:files file-id])
                                    :preview-id (get-in @store [:workspace-global :preview-id])})
                           (swap! rejected conj cause))
              event      (versions/restore-version-from-plugin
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
                                                (fn [_ _ & _]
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
                     (t/is (= {:file backup :preview-id nil} @at-reject)
                           "The live file is back before the plugin promise rejects"))
                   (rx/dispose! store)))))
      (tm/schedule 50 (fn []
                        (doseq [check @deferred] (check))
                        (done))))))

(defn- confirm-current-restore
  [store]
  (ptk/emit! store (versions/enter-restore (uuid/next)))
  (ptk/emit! store (versions/confirm-restore (:token (versions/get-version-controls @store)))))

(defn- ^:async with-restore
  [f & [save-response save-read]]
  (let [file-id  (uuid/next)
        page-id  (uuid/next)
        changes  [{:type :mod-page :id page-id :name "Earlier edit"}]
        history  {:index 0 :items [{:undo-changes changes :redo-changes changes}
                                   {:undo-changes changes :redo-changes changes}]}
        live     {:id file-id :vern 0 :revn 4 :data {:pages [] :pages-index {}}}
        restored (assoc live :vern 1 :revn 5)
        saved    (atom {:status :saved})
        tasks    (atom #{})
        requests (atom [])
        errors   (atom [])
        restore  (rx/subject)
        read     (rx/subject)
        store    (ptk/store {:state {:current-file-id file-id
                                     :current-team-id (uuid/next)
                                     :session-id (uuid/next)
                                     :workspace-load-id (uuid/next)
                                     :workspace-undo history
                                     :permissions {:can-edit true}
                                     :files {file-id live}}
                             :on-error #(swap! errors conj %)})]
    (try
      (await
       (mock/with-mocks*
         {refs/persistence saved
          st/state store
          st/ongoing-tasks tasks
          cf/flags (disj cf/flags :file-catch-up)
          mw/ask! (mock/stub (fn [_] (rx/empty)))
          rp/cmd! (mock/stub (fn [command params]
                               (when-not (= :delete-file-object-thumbnails command)
                                 (swap! requests conj [command params]))
                               (case command
                                 :update-file-v2 (rx/take 1 save-response)
                                 :restore-file-snapshot (rx/take 1 restore)
                                 :get-file-snapshot (rx/of live)
                                 :get-file (cond
                                             (not= "no-store" (::rp/cache (meta params))) (rx/of live)
                                             ;; A POST settled after reopening has its own read,
                                             ;; after the two initial restores and the new restore.
                                             (and save-read (= 4 (count (filter (comp #{:get-file} first) @requests))))
                                             (rx/take 1 save-read)
                                             :else (rx/take 1 read))
                                 :get-file-object-thumbnails (rx/of [])
                                 :delete-file-object-thumbnails (rx/of nil))))}
         (await (f {:file-id file-id :store store :restore restore :read read
                    :saved saved :history history :live live :restored restored
                    :requests requests :errors errors}))))
      (finally
        (rx/dispose! store)))))

(defn- wait-for-restore-request
  [requests command]
  (async/wait-for #(some (fn [[request]] (= request command)) @requests) (name command)))

(defn- ^:async with-linked-text-edit
  [broken scenario]
  (let [errors (atom [])]
    (cthi/reset-idmap!)
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store] :as fixture}]
         (let [library (-> (cthf/sample-file :library)
                           (ctho/add-simple-component :component :main :main-text
                                                      :child-params {:type :text :grow-type :auto-width
                                                                     :content (txt/change-text nil "Original")}))
               file    (-> (cthf/sample-file nil :id file-id)
                           (cthc/instantiate-component :component :copy :library library
                                                       :children-labels [:copy-text]))
               page-id (cthf/current-page-id file)
               text-id (cthi/id :copy-text)]
           (try
             (await
              (mock/with-mocks*
                {st/state         store
                 refs/persistence (l/derived :persistence store)
                 cf/flags         #{}}
                (ptk/emit! store
                           (thp/open-file-with-library file-id (:id library) page-id (:data file)
                                                       (cond-> (:data library) broken (dissoc :components)))
                           #(assoc % :workspace-load-id (uuid/next) :current-team-id (uuid/next))
                           (dwtx/initialize-text-reflow))
                (await (scenario (assoc fixture :errors errors :text-id text-id :page-id page-id)))))
             (finally
               (ptk/emit! store (ptk/data-event ::dw/finalize-workspace)
                          (dwtx/finalize-text-reflow))))))
       nil
       #(swap! errors conj [(ex-data %) (wrf/pending?)])))))

(defn- edit-linked-text
  [text-id value]
  (dwsh/update-shapes [text-id] #(update % :content txt/change-text value)
                      {:attrs #{:content}}))

(defn- ^:async check-restore-after-rejected-text-edit
  [buffered]
  (await
   (with-linked-text-edit
     true
     (^:async fn [{:keys [file-id page-id text-id store errors requests]}]
       (let [edit    (edit-linked-text text-id "Rejected")
             commits (atom [])
             sub     (->> (ptk/input-stream store)
                          (rx/filter dch/commit?)
                          (rx/subs! #(swap! commits conj @%)))]
         (try
           (if buffered
             (ptk/emit! store (dwsh/update-shapes-buffer-start)
                        edit
                        ;; Buffered builders do not supply objects to the
                        ;; validation marker generator. Exercise a validation
                        ;; failure at the real buffer commit boundary.
                        #(update-in % [::dwsh/update-shapes-buffer-changes page-id]
                                    pcb/validate-shapes page-id [(cthi/id :copy)] "test")
                        (dwsh/update-shapes-buffer-stop))
             (ptk/emit! store edit))
           (await (async/wait-for #(seq @errors) "the local validation rejects the edit"))
           (let [[[error pending-at-error]] @errors]
             (t/is (= :referential-integrity (:code error)))
             (t/is pending-at-error "the renderer bridge opens before the commit attempt"))
           (t/is (not (::dwsh/update-shapes-buffer @store)))
           (t/is (nil? (::dwsh/update-shapes-buffer-event @store)))
           (t/is (not (wrf/pending?)) "the rejected attempt releases its renderer bridge")
           (t/is (= "Original" (txt/content->text (thp/shape-attr store file-id page-id text-id :content))))
           (t/is (empty? @commits))
           (confirm-current-restore store)
           (if (wrf/pending?)
             (do (await (async/settle))
                 (t/is (= :draining (get-in @store [:workspace-versions :restore :phase]))))
             (await (wait-for-restore-request requests :restore-file-snapshot)))
           ;; Deferred thumbnail deletion can reach this shared transport mock.
           (t/is (= [:restore-file-snapshot]
                    (into [] (comp (map first) (remove #{:delete-file-object-thumbnails})) @requests)))
           (finally (rx/dispose! sub))))))))

(t/deftest ^:async a-rejected-text-edit-does-not-block-a-restore
  (await (check-restore-after-rejected-text-edit false)))

(t/deftest ^:async a-rejected-buffered-text-edit-does-not-block-a-restore
  (await (check-restore-after-rejected-text-edit true)))

(t/deftest ^:async a-refused-text-edit-does-not-cancel-the-previous-measurement
  (await
   (with-linked-text-edit
     false
     (^:async fn [{:keys [file-id page-id text-id store errors]}]
       (let [bridge   wrf/bridge-pending
             opened   (atom 0)
             finished (atom [])]
         (await
          (mock/with-mocks*
            {wrf/bridge-pending
             (fn [ids targets kind]
               (let [n (swap! opened inc)]
                 (rx/finalize #(swap! finished conj n) (bridge ids targets kind))))}
            (ptk/emit! store (edit-linked-text text-id "Accepted"))
            (t/is (= 1 @opened))
            (t/is (empty? @finished))
            (ptk/emit! store #(assoc-in % [:permissions :can-edit] false)
                       (edit-linked-text text-id "Refused"))
            (t/is (empty? @errors) "the edit gate denies the second attempt before validation")
            (t/is (= 2 @opened))
            (t/is (= [2] @finished))
            (t/is (= "Accepted" (txt/content->text (thp/shape-attr store file-id page-id text-id :content))))
            (t/is (wrf/pending?))
            (let [measurement (wrf/start! :text-measure [text-id])]
              (t/is (= [2 1] @finished) "starting the measurement releases the accepted bridge")
              (wrf/finish! measurement))
            (t/is (not (wrf/pending?))))))))))

(t/deftest ^:async confirming-a-direct-restore-blocks-new-local-commits
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history saved]}]
       (reset! saved {:status :pending})
       (let [committed (atom [])
             sub       (->> (ptk/input-stream store)
                            (rx/filter dch/commit?)
                            (rx/subs! #(swap! committed conj @%)))]
         (try
           (confirm-current-restore store)
           (ptk/emit! store (dch/commit-changes {:file-id file-id
                                                 :redo-changes [] :undo-changes []
                                                 :ignore-save-lock true})
                      dwu/undo dwu/redo (dwu/undo-to-index -1))
           (t/is (empty? @committed))
           (t/is (= history (:workspace-undo @store)))
           (t/is (true? (get-in @store [:permissions :can-edit])))
           (finally (rx/dispose! sub))))))))

(t/deftest ^:async restore-waits-for-the-layout-worker-shape-buffer-and-save
  (await
   (with-restore
     (^:async fn [{:keys [file-id store saved requests]}]
       (let [task      (wrf/start! :layout-worker #{(uuid/next)})
             context   (dch/get-commit-context @store file-id)
             committed (atom [])
             sub       (->> (ptk/input-stream store)
                            (rx/filter dch/commit?)
                            (rx/subs! #(do (reset! saved {:status :pending})
                                           (swap! committed conj @%))))]
         (try
           (ptk/emit! store (dwsh/update-shapes-buffer-start))
           (confirm-current-restore store)
           (await (async/settle))
           (t/is (empty? @requests) "The initial empty save queue is not enough")
           (ptk/emit! store (dch/commit-changes {:redo-changes [] :undo-changes []
                                                 ::dch/derived-from context}))
           (t/is (= 1 (count @committed)) "Previously accepted work joins the drain")
           (wrf/finish! task)
           (await (async/settle))
           (t/is (empty? @requests) "The shape buffer is still open")
           (ptk/emit! store (dwsh/update-shapes-buffer-stop))
           (await (async/settle))
           (t/is (empty? @requests) "The derived commit has not settled")
           (reset! saved {:status :saved})
           (await (wait-for-restore-request requests :restore-file-snapshot))
           (finally
             (wrf/finish! task)
             (rx/dispose! sub))))))))

(t/deftest ^:async a-derived-layout-does-not-commit-an-uncommitted-shape-draft
  (await
   (with-restore
     (^:async fn [{:keys [file-id store saved requests]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             options  {:page-id page-id}
             context  (dch/get-commit-context @store file-id)]
         (reset! saved {:status :pending})
         (ptk/emit! store #(assoc-in % [:files file-id :data] (thp/file-data page-id shape-id "Base"))
                    (dwsh/update-shapes-buffer-start)
                    (dwsh/update-shapes [shape-id] #(assoc % :name "Draft") options))
         (confirm-current-restore store)
         (ptk/emit! store (dwsh/update-shapes [shape-id]
                                              #(update % :name str " derived")
                                              (assoc options ::dch/derived-from context))
                    (dwsh/update-shapes-buffer-stop))
         (t/is (= "Base derived" (thp/shape-name store file-id page-id shape-id)))
         (t/is (empty? @requests)))))))

(t/deftest ^:async a-failed-restore-cancels-an-undo-already-waiting-on-an-action
  (await
   (with-restore
     (^:async fn [{:keys [store history restore requests errors]}]
       (let [group (uuid/next)
             cause (ex-info "Restore connection failed" {:type :network})]
         (ptk/emit! store (dwu/start-action group) dwu/undo)
         (confirm-current-restore store)
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (ptk/emit! store #(assoc-in % [:permissions :can-edit] false))
         (rx/error! restore cause)
         (await (async/wait-for #(seq @errors) "the restore error is reported"))
         (ptk/emit! store (dwu/finish-action group))
         (t/is (= (:index history) (get-in @store [:workspace-undo :index])))
         (t/is (= (:items history) (get-in @store [:workspace-undo :items])))
         (t/is (false? (get-in @store [:permissions :can-edit])))
         (t/is (nil? (versions/get-version-controls @store)))
         (t/is (= [cause] @errors))
         (t/is (= [:restore-file-snapshot] (mapv first @requests))))))))

(t/deftest cancelling-gestures-discards-a-pending-duplicate-move
  (let [stream (rx/subject)
        events (atom [])
        sub    (->> (ptk/watch (#'dwt/start-move-duplicate nil) {} stream)
                    (rx/subs! #(swap! events conj (ptk/type %))))]
    (try
      (rx/push! stream (ptk/data-event ::plk/cancel-gestures))
      (rx/push! stream (ptk/data-event ::dws/duplicate-selected))
      (t/is (= [::dwt/cancel-transform] @events))
      (finally (rx/dispose! sub)))))

(t/deftest ^:async a-failed-pre-restore-save-keeps-history-and-does-not-send-the-restore
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history saved requests errors]}]
       (let [lock {:read-only? true}]
         (ptk/emit! store #(assoc % :workspace-global {:read-only? true :persistence-lock lock}))
         (reset! saved {:status :error :error {:code :missing-commit}})
         (confirm-current-restore store)
         (await (async/wait-for #(seq @errors) "the save error is reported"))
         (t/is (= :missing-commit (:code (ex-data (first @errors)))))
         (t/is (empty? @requests))
         (t/is (= history (:workspace-undo @store)))
         (t/is (not (dch/restore-edit-blocked? @store file-id)))
         (t/is (plk/locked? @store))
         (t/is (= lock (get-in @store [:workspace-global :persistence-lock]))))))))

(t/deftest ^:async a-successful-plugin-restore-clears-history-only-when-it-installs
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history restore read restored requests errors]}]
       (let [resolved (atom [])]
         (ptk/emit! store (versions/restore-version-from-plugin
                           file-id (uuid/next) #(swap! resolved conj %) #(swap! errors conj %)))
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (rx/push! restore nil)
         (await (wait-for-restore-request requests :get-file))
         (t/is (empty? @resolved))
         (t/is (= history (:workspace-undo @store)))
         (let [[_ params] (some #(when (= :get-file (first %)) %) @requests)]
           (t/is (= "no-store" (::rp/cache (meta params)))))
         (rx/push! read restored)
         (await (async/wait-for #(= [1] @resolved) "the matching restore installs"))
         (t/is (= 1 (get-in @store [:files file-id :vern])))
         (t/is (= {} (:workspace-undo @store)))
         (t/is (empty? @errors)))))))

(t/deftest ^:async a-plugin-restore-read-failure-reports-that-the-restore-was-saved
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history restore read requests]}]
       (let [resolved (atom [])
             rejected (atom [])]
         (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next)
                                                                #(swap! resolved conj %) #(swap! rejected conj %)))
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (rx/push! restore nil)
         (await (wait-for-restore-request requests :get-file))
         (rx/error! read (ex-info "Could not read the file" {:type :network}))
         (await (async/wait-for #(seq @rejected) "the plugin is told that the page could not be loaded"))
         (t/is (empty? @resolved))
         (t/is (= {:type :persistence :code :restore-read-failed :restore-persisted true}
                  (ex-data (first @rejected))))
         (t/is (= history (:workspace-undo @store)))
         (t/is (not (dch/restore-edit-blocked? @store file-id))))))))

(t/deftest ^:async a-restore-bundle-for-an-earlier-opening-does-not-install
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history live restore read restored requests]}]
       (confirm-current-restore store)
       (await (wait-for-restore-request requests :restore-file-snapshot))
       (rx/push! restore nil)
       (await (wait-for-restore-request requests :get-file))
       (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
       (rx/push! read restored)
       (t/is (= live (get-in @store [:files file-id])))
       (t/is (= history (:workspace-undo @store)))))))

(t/deftest ^:async an-ordinary-bundle-does-not-complete-an-ongoing-restore
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history restore read restored requests]}]
       (ptk/emit! store #(assoc-in % [:files file-id :vern] 42))
       (confirm-current-restore store)
       (await (wait-for-restore-request requests :restore-file-snapshot))
       (rx/push! restore nil)
       (await (wait-for-restore-request requests :get-file))
       (ptk/emit! store (dw/initialize-file (:current-team-id @store) file-id))
       (t/is (= history (:workspace-undo @store)))
       (t/is (dch/restore-edit-blocked? @store file-id))
       (rx/push! read restored)
       (t/is (= 1 (get-in @store [:files file-id :vern]))
             "the newer revision can have a lower version ID")
       (t/is (= {} (:workspace-undo @store)))
       (t/is (not (dch/restore-edit-blocked? @store file-id)))))))

(t/deftest ^:async a-plugin-read-cannot-release-a-direct-restores-edit-gate
  (await
   (with-restore
     (^:async fn [{:keys [file-id store saved history live restore read restored requests]}]
       (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next) identity identity))
       (rx/push! restore nil)
       (await (wait-for-restore-request requests :get-file))
       (reset! saved {:status :pending})
       (confirm-current-restore store)
       (rx/push! read restored)
       (t/is (dch/restore-edit-blocked? @store file-id))
       (t/is (= live (get-in @store [:files file-id])))
       (t/is (= history (:workspace-undo @store)))))))

(defn- ^:async plugin-install-during-confirmation
  [read-already-started? cancel-before-result?]
  (await
   (with-restore
     (^:async fn [{:keys [file-id store restore read restored requests errors]}]
       (let [resolved       (atom [])
             direct-version (uuid/next)
             open-dialog    #(ptk/emit! store (versions/enter-restore direct-version))]
         (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next)
                                                                #(swap! resolved conj %) #(swap! errors conj %)))
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (when-not read-already-started?
           (open-dialog))
         (rx/push! restore nil)
         (await (wait-for-restore-request requests :get-file))
         (when read-already-started?
           (open-dialog))
         (let [confirmation (versions/get-version-controls @store)]
           (when cancel-before-result?
             (ptk/emit! store (versions/cancel-restore (:token confirmation))))
           (rx/push! read restored)
           (t/is (= (when-not cancel-before-result? confirmation)
                    (versions/get-version-controls @store)))
           (t/is (= direct-version (:snapshot-id confirmation)))
           (t/is (= restored (get-in @store [:files file-id])))
           (t/is (= {} (:workspace-undo @store)))
           (when-not cancel-before-result?
             (ptk/emit! store (versions/cancel-restore (:token confirmation))))
           (t/is (nil? (versions/get-version-controls @store)))
           (t/is (= restored (get-in @store [:files file-id])))
           (t/is (= [1] @resolved))
           (t/is (= 1 (count (filter (comp #{:restore-file-snapshot} first) @requests))))
           (t/is (empty? @errors))))))))

(t/deftest ^:async a-plugin-restore-installs-while-the-direct-dialog-is-open
  (await (plugin-install-during-confirmation false false)))

(t/deftest ^:async the-direct-dialog-does-not-invalidate-the-pending-plugin-read
  (await (plugin-install-during-confirmation true false)))

(t/deftest ^:async cancelling-the-direct-dialog-before-the-plugin-read-does-not-drop-the-read
  (await (plugin-install-during-confirmation true true)))

(t/deftest ^:async the-direct-restore-started-after-plugin-install-requires-a-newer-base
  (await
   (with-restore
     (^:async fn [{:keys [file-id store restore read restored requests errors]}]
       (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next) identity identity)
                  (versions/enter-restore (uuid/next)))
       (rx/push! restore nil)
       (await (wait-for-restore-request requests :get-file))
       (rx/push! read restored)
       (ptk/emit! store (versions/confirm-restore (:token (versions/get-version-controls @store))))
       (await (async/wait-for #(= 2 (count (filter (comp #{:restore-file-snapshot} first) @requests)))
                              "the explicit confirmation launches the direct restore"))
       (rx/push! restore nil)
       (await (async/wait-for #(= 2 (count (filter (comp #{:get-file} first) @requests)))
                              "the direct restore requests a fresh base"))
       (rx/push! read restored)
       (t/is (= :stale-restored-file (:code (ex-data (first @errors)))))
       (t/is (= restored (get-in @store [:files file-id])))
       (t/is (dch/restore-edit-blocked? @store file-id))))))

(t/deftest ^:async a-plugin-confirmation-during-the-direct-read-still-needs-verification
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history restore read restored requests errors]}]
       (let [commands #(mapv first @requests)
             count-of (fn [cmd] (count (filter #{cmd} (commands))))
             resolved (atom [])]
         (confirm-current-restore store)
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (rx/push! restore nil)
         (await (wait-for-restore-request requests :get-file))
         (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next)
                                                                #(swap! resolved conj %) #(swap! errors conj %)))
         (await (async/wait-for #(= 2 (count-of :restore-file-snapshot)) "the plugin sends its restore"))
         (rx/push! restore nil)
         (t/is (empty? @resolved))
         (t/is (= 1 (count-of :get-file)) "the plugin does not replace the direct read or its lock")
         (rx/push! read restored)
         (await (async/wait-for #(= 2 (count-of :get-file)) "a fresh GET verifies the late plugin confirmation"))
         (t/is (empty? @resolved) "the first read did not cover that confirmation")
         (t/is (not (dch/restore-edit-blocked? @store file-id)))
         (ptk/emit! store #(assoc % :workspace-undo history))
         (rx/push! read restored)
         (await (async/wait-for #(= [1] @resolved) "the second read verifies the confirmation"))
         (t/is (= 2 (count-of :restore-file-snapshot)) "a pending read never resends the restore")
         (t/is (= history (:workspace-undo @store)) "verifying an already installed base keeps its newer undo")
         (t/is (empty? @errors)))))))

(defn- ^:async begin-plugin-verification
  [{:keys [file-id store restore read requests]} direct-file]
  (letfn [(count-command [cmd]
            (count (filter (comp #{cmd} first) @requests)))]
    (confirm-current-restore store)
    (await (wait-for-restore-request requests :restore-file-snapshot))
    (rx/push! restore nil)
    (await (wait-for-restore-request requests :get-file))
    (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next) identity #(throw %)))
    (await (async/wait-for #(= 2 (count-command :restore-file-snapshot)) "the plugin restore starts"))
    (rx/push! restore nil)
    (rx/push! read direct-file)
    (await (async/wait-for #(= 2 (count-command :get-file)) "the late confirmation starts a verification GET"))))

(t/deftest ^:async a-newer-revision-of-the-installed-version-keeps-editor-history
  (await
   (with-restore
     (^:async fn [{:keys [store file-id read restored requests errors] :as fixture}]
       (let [page-id (uuid/next)
             page-path [:files file-id :data :pages-index page-id]
             restored (assoc restored :data {:pages [page-id]
                                             :pages-index {page-id {:id page-id :name "Original" :objects {}}}})
             rename (fn [from to]
                      (dch/commit-changes {:redo-changes [{:type :mod-page :id page-id :name to}]
                                           :undo-changes [{:type :mod-page :id page-id :name from}]}))]
         (await (begin-plugin-verification fixture restored))
         (ptk/emit! store (ptk/reify ::record-undo
                            ptk/WatchEvent
                            (watch [_ _ stream] (dwu/watch-commits stream)))
                    #(assoc % :current-page-id page-id)
                    (rename "Original" "First edit")
                    (rename "First edit" "Second edit")
                    dwu/undo)
         (t/is (= "First edit" (get-in @store (conj page-path :name))))
         (let [history (:workspace-undo @store)
               peer    (-> restored
                           (update :revn inc)
                           (update-in [:data :pages-index page-id] assoc :name "First edit" :background "#123456"))]
           (rx/push! read peer)
           (await (async/wait-for-store store #(= "#123456" (get-in @store (conj page-path :background)))
                                        "the GET installs the peer's edit"))
           (t/is (= history (:workspace-undo @store)))
           (ptk/emit! store dwu/redo)
           (t/is (= "Second edit" (get-in @store (conj page-path :name))))
           (t/is (= "#123456" (get-in @store (conj page-path :background)))))
         (t/is (= 2 (count (filter (comp #{:get-file} first) @requests))))
         (t/is (= 2 (count (filter (comp #{:restore-file-snapshot} first) @requests))))
         (t/is (empty? @errors)))))))

(t/deftest ^:async a-plugin-verification-does-not-replay-the-save-it-already-includes
  (let [save (rx/subject)]
    (await
     (with-restore
       (^:async fn [{:keys [store file-id restored read requests errors] :as fixture}]
         (let [page-id (uuid/next)
               page-path [:files file-id :data :pages-index page-id]
               posts (fn [] (filter (comp #{:update-file-v2} first) @requests))]
           (await (begin-plugin-verification fixture restored))
           (ptk/emit! store (dps/initialize-persistence)
                      (dch/commit-changes {:redo-changes [{:type :add-page :id page-id :name "Created locally"}]
                                           :undo-changes [{:type :del-page :id page-id}]})
                      ::dps/force-persist)
           (await (wait-for-restore-request requests :update-file-v2))
           (let [[_ first-post] (first (posts))
                 pending-id (:commit-id (first (:commits first-post)))
                 server (-> @store
                            (get-in [:files file-id])
                            (assoc :revn (+ 2 (:revn first-post)))
                            (assoc-in [:data :pages-index page-id :background] "#123456"))]
             (ptk/emit! store
                        (dch/commit-changes {:redo-changes [{:type :mod-page :id page-id :name "Later edit"}]
                                             :undo-changes [{:type :mod-page :id page-id :name "Created locally"}]}))
             (rx/push! read server)
             (t/is (= (:revn first-post) (get-in @store [:files file-id :revn]))
                   "the GET does not certify or install over the POST while it is in flight")
             (t/is (= 1 (count (posts))))
             (rx/push! save (thp/save-response (:revn first-post) (:vern first-post)))
             (await (async/wait-for-store store #(= "#123456" (get-in @store (conj page-path :background)))
                                          "the GET installs after the save is settled without replaying page creation"))
             (t/is (= "Later edit" (get-in @store (conj page-path :name))))
             (ptk/emit! store ::dps/force-persist)
             (await (async/wait-for #(= 2 (count (posts))) "the later edit still saves"))
             (let [[_ next-post] (last (posts))]
               (t/is (not-any? #(= pending-id (:commit-id %)) (:commits next-post)))
               (rx/push! save (thp/save-response (:revn next-post) (:vern next-post))))
             (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                          "the later edit's save settles")))
           (t/is (empty? @errors))))
       save))))

(t/deftest ^:async a-plugin-verification-cannot-roll-back-an-acknowledged-edit
  (let [save (rx/subject)]
    (await
     (with-restore
       (^:async fn [{:keys [store file-id restored read requests errors] :as fixture}]
         (let [page-id   (uuid/next)
               page-path [:files file-id :data :pages-index page-id]
               original  (assoc restored :data {:pages [page-id]
                                                :pages-index {page-id {:id page-id :name "Original" :objects {}}}})
               rename    (fn [from to]
                           (dch/commit-changes {:redo-changes [{:type :mod-page :id page-id :name to}]
                                                :undo-changes [{:type :mod-page :id page-id :name from}]}))]
           (await (begin-plugin-verification fixture original))
           (ptk/emit! store (dps/initialize-persistence) (tohs/watch-undo-stack)
                      (rename "Original" "Saved edit") (rename "Saved edit" "Undone edit") dwu/undo
                      ::dps/force-persist)
           (await (wait-for-restore-request requests :update-file-v2))
           (let [[_ {:keys [revn vern]}] (first (filter (comp #{:update-file-v2} first) @requests))]
             (rx/push! save (thp/save-response revn vern))
             (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                          "the POST is acknowledged before the old GET arrives"))
             (let [file    (get-in @store [:files file-id])
                   history (:workspace-undo @store)]
               (t/is (= (inc revn) (:revn file)))
               (t/is (= 0 (:index history)) "the real edits left a redo entry")
               (t/is (= "Saved edit" (get-in @store (conj page-path :name))))
               (t/is (< (:revn original) (:revn file)))
               (rx/push! read original)
               (await (async/settle))
               (t/is (= file (get-in @store [:files file-id])))
               (t/is (= history (:workspace-undo @store)))
               (t/is (nil? (get-in @store [:workspace-versions :plugin-restore])))
               (t/is (nil? (get-in @store [:workspace-versions :restore-read])))
               (t/is (= {:restore-file-snapshot 2 :get-file 2 :update-file-v2 1}
                        (select-keys (frequencies (map first @requests))
                                     [:restore-file-snapshot :get-file :update-file-v2])))))
           (t/is (empty? @errors))))
       save))))

(t/deftest ^:async a-plugin-verification-waiting-for-a-post-cannot-affect-a-new-opening
  (let [save      (rx/subject)
        save-read (rx/subject)]
    (await
     (with-restore
       (^:async fn [{:keys [store file-id restored restore read requests errors] :as fixture}]
         (let [page-id (uuid/next)
               counts  #(frequencies (map first @requests))]
           (await (begin-plugin-verification fixture restored))
           (ptk/emit! store (dps/initialize-persistence)
                      (dch/commit-changes {:redo-changes [{:type :add-page :id page-id :name "Saved page"}]
                                           :undo-changes [{:type :del-page :id page-id}]})
                      ::dps/force-persist)
           (await (wait-for-restore-request requests :update-file-v2))
           (let [opening-id (:workspace-load-id @store)
                 live       (get-in @store [:files file-id])
                 old-get    (-> live (update :revn + 2) (assoc :name "Old opening"))
                 entered    (async/observe (->> (ptk/input-stream store)
                                                (rx/filter (ptk/type? ::dps/reconcile-plugin-restore-read))
                                                (rx/take 1)))]
             (rx/push! read old-get)
             (await entered)
             (t/is (= live (get-in @store [:files file-id])) "the GET is waiting for the old POST")
             (ptk/emit! store #(ptk/update (dw/initialize-workspace (:current-team-id %) file-id) %)
                        (versions/restore-version-from-plugin file-id (uuid/next) identity #(throw %)))
             (t/is (not= opening-id (:workspace-load-id @store)))
             (t/is (= (:vern live) (get-in @store [:files file-id :vern])))
             (await (async/wait-for #(= 3 (:restore-file-snapshot (counts))) "the new opening confirms its own restore"))
             (rx/push! restore nil)
             (await (async/wait-for #(= 3 (:get-file (counts))) "the new opening has its own plugin GET"))
             (let [demand   (get-in @store [:workspace-versions :plugin-restore])
                   request  (get-in @store [:workspace-versions :restore-read])
                   history  (:workspace-undo @store)
                   answer   (thp/save-response (:revn live) (:vern live))
                   recovery (assoc live :revn (:revn (peek (:written answer))))]
               (rx/push! save answer)
               (await (async/wait-for #(= 4 (:get-file (counts))) "normal save recovery has its own GET"))
               (rx/push! save-read recovery)
               (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                            "the old POST settles through its own recovery"))
               (t/is (= recovery (get-in @store [:files file-id])) "the old plugin GET never installs")
               (t/is (= history (:workspace-undo @store)))
               (t/is (= demand (get-in @store [:workspace-versions :plugin-restore])))
               (t/is (= request (get-in @store [:workspace-versions :restore-read])))
               (let [next-file (-> recovery (update :vern inc) (update :revn inc) (assoc :name "Current opening"))]
                 (rx/push! read next-file)
                 (await (async/wait-for-store store #(nil? (get-in @store [:workspace-versions :plugin-restore]))
                                              "only the new restore GET settles its demand"))
                 (t/is (= next-file (get-in @store [:files file-id]))))
               (t/is (= 1 (:update-file-v2 (counts))))
               (t/is (= 3 (:restore-file-snapshot (counts))))
               (t/is (empty? @errors))))))
       save save-read))))

(t/deftest ^:async a-same-version-plugin-read-reconciles-the-live-file-behind-a-preview
  (await
   (with-restore
     (^:async fn [{:keys [store file-id read restored live errors] :as fixture}]
       (let [token-set (ctob/make-token-set
                        :name "Active"
                        :tokens {"size" (ctob/make-token :name "size" :type :sizing :value "24")})
             set-id    (ctob/get-id token-set)
             tokens    (ctob/add-set (ctob/make-tokens-lib) token-set)
             token-id  (:id (ctob/get-token-by-name tokens "Active" "size"))
             restored  (update restored :data assoc :id file-id :tokens-lib tokens
                               :tokens-status (ctos/make-tokens-status :active-set-ids #{set-id}))
             newer     (-> restored
                           (update :revn inc)
                           (update-in [:data :tokens-lib] ctob/update-token set-id token-id #(assoc % :value "32")))
             effects   (atom [])
             sub       (->> (ptk/input-stream store)
                            (rx/filter (ptk/type? ::dwtp/propagate-workspace-tokens))
                            (rx/subs! (fn [_] (swap! effects conj (get-in @store [:files file-id])))))]
         (try
           (await (begin-plugin-verification fixture restored))
           (ptk/emit! store (versions/enter-preview (uuid/next)))
           (let [preview (versions/get-version-controls @store)]
             (t/is (= :preview (:phase preview)))
             (rx/push! read newer)
             (await (async/wait-for-store store #(= newer (get-in @store [:workspace-versions :backup]))
                                          "the GET updates the hidden live base"))
             (t/is (= preview (versions/get-version-controls @store)))
             (t/is (= live (get-in @store [:files file-id])))
             (t/is (empty? @effects) "the historical view does not receive token propagation")
             (ptk/emit! store (versions/exit-preview (:token preview)))
             (await (async/wait-for #(seq @effects) "token propagation is delivered on preview exit"))
             (t/is (= newer (get-in @store [:files file-id])))
             (ptk/emit! store (dps/finish-preview-effects file-id))
             (await (async/settle))
             (t/is (= [newer] @effects) "propagation sees the live base exactly once"))
           (t/is (empty? @errors))
           (finally
             (rx/dispose! sub))))))))

(t/deftest ^:async a-plugin-read-of-a-different-version-still-clears-history
  (await
   (with-restore
     (^:async fn [{:keys [store file-id history read restored errors] :as fixture}]
       (let [replacement (-> restored (update :vern inc) (update :revn inc))]
         (await (begin-plugin-verification fixture restored))
         (ptk/emit! store #(assoc % :workspace-undo history))
         (rx/push! read replacement)
         (t/is (= replacement (get-in @store [:files file-id])))
         (t/is (= {} (:workspace-undo @store)))
         (t/is (empty? @errors)))))))

(t/deftest ^:async a-failed-direct-restore-resumes-the-confirmed-plugin-read
  (await
   (with-restore
     (^:async fn [{:keys [file-id store saved restore read restored requests errors]}]
       (let [resolved (atom [])
             commands #(mapv first @requests)]
         (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next)
                                                                #(swap! resolved conj %) #(swap! errors conj %)))
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (reset! saved {:status :pending})
         (confirm-current-restore store)
         (rx/push! restore nil)
         (t/is (empty? @resolved))
         (t/is (= [:restore-file-snapshot] (commands)))
         (reset! saved {:status :saved})
         (await (async/wait-for #(= [:restore-file-snapshot :restore-file-snapshot] (commands))
                                "the direct RPC starts after the previous saves finish"))
         (rx/error! restore (ex-info "Direct restore failed" {:type :validation}))
         (await (wait-for-restore-request requests :get-file))
         (rx/push! read restored)
         (await (async/wait-for #(= [1] @resolved) "the resumed plugin read installs"))
         (t/is (= restored (get-in @store [:files file-id])))
         (t/is (= {} (:workspace-undo @store)))
         (t/is (not (dch/restore-edit-blocked? @store file-id)))
         (t/is (= 1 (count @errors))))))))

(t/deftest ^:async a-direct-read-covers-the-plugin-confirmation-it-started-after
  (await
   (with-restore
     (^:async fn [{:keys [file-id store saved restore read restored requests errors]}]
       (let [resolved (atom [])
             commands #(into [] (comp (map first) (filter #{:get-file :restore-file-snapshot})) @requests)]
         (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next)
                                                                #(swap! resolved conj %) #(swap! errors conj %)))
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (reset! saved {:status :pending})
         (confirm-current-restore store)
         (rx/push! restore nil)
         (t/is (empty? @resolved))
         (t/is (= [:restore-file-snapshot] (commands)))
         (reset! saved {:status :saved})
         (await (async/wait-for #(= [:restore-file-snapshot :restore-file-snapshot] (commands))
                                "the direct RPC starts after the plugin confirmation"))
         (rx/push! restore nil)
         (await (wait-for-restore-request requests :get-file))
         (rx/push! read restored)
         (await (async/wait-for #(= [1] @resolved) "the direct read covers the earlier confirmation"))
         (t/is (= [:restore-file-snapshot :restore-file-snapshot :get-file] (commands)))
         (t/is (= restored (get-in @store [:files file-id])))
         (t/is (not (dch/restore-edit-blocked? @store file-id)))
         (t/is (empty? @errors)))))))

(t/deftest ^:async reopening-discards-the-confirmed-plugin-read-for-the-earlier-opening
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history live restore read restored requests errors]}]
       (let [resolved (atom [])]
         (ptk/emit! store (versions/restore-version-from-plugin file-id (uuid/next)
                                                                #(swap! resolved conj %) #(swap! errors conj %)))
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (rx/push! restore nil)
         (await (wait-for-restore-request requests :get-file))
         (ptk/emit! store #(assoc % :workspace-load-id (uuid/next))
                    (ptk/data-event ::dw/initialize-workspace)
                    (dw/resume-plugin-restore))
         (rx/push! read restored)
         (t/is (= live (get-in @store [:files file-id])))
         (t/is (= history (:workspace-undo @store)))
         (t/is (= [:restore-file-snapshot :get-file]
                  (into [] (comp (map first) (filter #{:get-file :restore-file-snapshot})) @requests)))
         (await (async/wait-for #(seq @errors) "the plugin is told that the opening changed"))
         (t/is (empty? @resolved))
         (t/is (= {:type :persistence :code :restore-opening-changed :restore-persisted true}
                  (ex-data (first @errors)))))))))

(t/deftest ^:async a-confirmed-restore-installs-a-wrapped-version-only-after-reading-it
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history live restore read requests errors]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             live     (assoc live :vern 2147483647 :data (thp/file-data page-id shape-id "Before restore"))
             restored (assoc live :vern -2147483648 :revn 5
                             :data (thp/file-data page-id shape-id "Restored"))]
         (ptk/emit! store #(assoc-in % [:files file-id] live))
         (confirm-current-restore store)
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (t/is (not-any? (comp #{:get-file} first) @requests))
         (await (async/observe (rx/of nil) :on-next #(rx/push! restore %)))
         (await (wait-for-restore-request requests :get-file))
         (let [[_ params] (first (filter (comp #{:get-file} first) @requests))]
           (t/is (= "no-store" (::rp/cache (meta params)))))
         (t/is (= live (get-in @store [:files file-id])) "the nil RPC response does not install a base")
         (t/is (= history (:workspace-undo @store)))
         (t/is (dch/restore-edit-blocked? @store file-id))
         (await (async/observe (rx/of restored) :on-next #(rx/push! read %)))
         (await (async/wait-for-store store #(= -2147483648 (get-in @store [:files file-id :vern]))
                                      "the restore read installs the wrapped version"))
         (t/is (= 5 (get-in @store [:files file-id :revn])))
         (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id)))
         (t/is (empty? (:workspace-undo @store)))
         (t/is (not (dch/restore-edit-blocked? @store file-id)))
         (t/is (empty? @errors)))))))

(t/deftest ^:async a-confirmed-restore-cannot-install-the-replaced-version
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history live restore read requests errors]}]
       (confirm-current-restore store)
       (await (wait-for-restore-request requests :restore-file-snapshot))
       (rx/push! restore nil)
       (await (wait-for-restore-request requests :get-file))
       (rx/push! read live)
       (t/is (= :stale-restored-file (:code (ex-data (first @errors)))))
       (t/is (= live (get-in @store [:files file-id])))
       (t/is (= history (:workspace-undo @store)))
       (t/is (dch/restore-edit-blocked? @store file-id))))))

(t/deftest ^:async a-failed-read-does-not-unlock-a-confirmed-restore
  (await
   (with-restore
     (^:async fn [{:keys [file-id store history live restore read requests errors]}]
       (let [cause (ex-info "Restored file could not load" {:type :network})]
         (confirm-current-restore store)
         (await (wait-for-restore-request requests :restore-file-snapshot))
         (rx/push! restore nil)
         (await (wait-for-restore-request requests :get-file))
         (rx/error! read cause)
         (t/is (= [cause] @errors))
         (t/is (= live (get-in @store [:files file-id])))
         (t/is (= history (:workspace-undo @store)))
         (t/is (dch/restore-edit-blocked? @store file-id)))))))

(t/deftest ^:async an-installed-restore-allows-a-fresh-font-scan-after-paint
  (await
   (with-restore
     (^:async fn [{:keys [file-id store restore read restored requests errors]}]
       (let [page-id    (uuid/next)
             init-calls (atom [])]
         (fdf/mark-page-deleted-fonts-scanned file-id page-id)
         (try
           (await
            (mock/with-mocks*
              {dwpg/initialize-page
               (fn [fid pid & opts]
                 (swap! init-calls conj {:file-id fid :page-id pid :opts (vec opts)
                                         :scan-needed? (fdf/page-needs-deleted-fonts-scan? fid pid)})
                 (ptk/data-event ::stub-initialize-page))}
              (ptk/emit! store #(assoc % :current-page-id page-id))
              (confirm-current-restore store)
              (await (wait-for-restore-request requests :restore-file-snapshot))
              (rx/push! restore nil)
              (await (wait-for-restore-request requests :get-file))
              (t/is (false? (fdf/page-needs-deleted-fonts-scan? file-id page-id)))
              (rx/push! read restored)
              (await (async/wait-for #(seq @init-calls) "the restored page initializes"))
              (t/is (= [{:file-id file-id :page-id page-id :opts [] :scan-needed? true}]
                       @init-calls)
                    "the restored page needs a new scan and must wait for page-painted")
              (t/is (empty? @errors))))
           (finally
             (fdf/clear-fixed-pages-state))))))))

(t/deftest ^:async exit-preview-reinitializes-page-waiting-for-paint
  (let [file-id    (uuid/next)
        page-id    (uuid/next)
        state      {:current-file-id file-id
                    :current-page-id page-id
                    :workspace-versions {:backup {:id file-id}}}
        init-calls (atom [])]
    (await
     (mock/with-mocks*
       {dwpg/initialize-page
        (fn [fid pid & opts]
          (swap! init-calls conj {:file-id fid :page-id pid :opts (vec opts)})
          (ptk/data-event ::stub-initialize-page))}
       (->> (ptk/watch (versions/exit-preview) state (rx/empty))
            (rx/subs! (fn [_])))
       (t/is (= 1 (count @init-calls)))
       (t/is (= file-id (:file-id (first @init-calls))))
       (t/is (= page-id (:page-id (first @init-calls))))
       (t/is (empty? (:opts (first @init-calls)))
             "must wait for page-painted; do not pass :wait-paint? false")))))

(defn- plugin-restore
  "Start a plugin restore of a version on `stream`. Returns the atoms of
  what it resolves and rejects, and the subscription to end."
  [stream state file-id]
  (let [events   (atom [])
        resolved (atom [])
        rejected (atom [])
        event    (versions/restore-version-from-plugin file-id (uuid/next)
                                                       #(swap! resolved conj %)
                                                       #(swap! rejected conj %))]
    {:events events
     :resolved resolved
     :rejected rejected
     :sub      (rx/subs! #(swap! events conj %) (fn [_]) (ptk/watch event state stream))}))

;; Scenario: the current page is checked while a plugin restores a version.
;; Proves: the promise resolves when the page of the restored file holds
;; its token values, not on a check of the page before.
(t/deftest ^:async a-plugin-restore-resolves-once-the-restored-page-is-ready
  (let [stream (rx/subject)
        answer (rx/subject)
        opening {:current-file-id (uuid/next) :workspace-load-id (uuid/next)}
        page-id (uuid/next)]
    (await
     (mock/with-mocks*
       {refs/persistence (atom {:status :saved})
        st/state         (atom opening)
        rp/cmd!          (mock/stub (fn [_ _] answer))}
       (let [{:keys [events resolved sub]} (plugin-restore stream opening (:current-file-id opening))
             scope {:opening opening :page-id page-id :vern 2}
             ready #(rx/push! stream (ptk/data-event :app.main.data.workspace.tokens.correction/tokens-ready %))]
         (ready (assoc scope :vern 1))
         (await (async/settle))
         (t/is (empty? @resolved) "not before the restore answers")
         (rx/push! answer {})
         (rx/end! answer)
         (await (async/wait-for #(some (ptk/type? ::versions/initialize-version) @events)
                                "the restore confirmation requests a read"))
         (let [confirmation (some #(when (ptk/type? ::versions/initialize-version %) (:id @%)) @events)
               installed    (assoc scope :confirmation-id confirmation)]
           (rx/push! stream (ptk/data-event ::dw/bundle-fetched nil))
           (rx/push! stream
                     (ptk/data-event ::dw/plugin-restore-installed (assoc installed :confirmation-id (uuid/next))))
           (ready scope)
           (await (async/settle))
           (t/is (empty? @resolved) "another read cannot satisfy this promise")
           (rx/push! stream (ptk/data-event ::dw/plugin-restore-installed installed))
           (ready (assoc scope :vern 1))
           (ready (assoc scope :page-id (uuid/next)))
           (ready (assoc scope :preview-id (uuid/next)))
           (await (async/settle))
           (t/is (empty? @resolved) "a different base or page, or a preview, cannot satisfy this promise")
           (ready scope)
           (await (async/wait-for #(= [1] @resolved) "the restored live page is ready"))
           (rx/dispose! sub)))))))

;; Scenario: the current page is checked and then the restore fails.
;; Proves: the plugin promise is rejected, not resolved.
(t/deftest ^:async a-failed-plugin-restore-is-not-resolved-by-a-check-of-the-page
  (let [stream (rx/subject)
        answer (rx/subject)
        state  {:current-file-id (uuid/next) :workspace-load-id (uuid/next)}]
    (await
     (mock/with-mocks*
       {refs/persistence (atom {:status :saved})
        st/state         (atom state)
        rp/cmd!          (mock/stub (fn [_ _] answer))}
       (let [{:keys [resolved rejected sub]} (plugin-restore stream state (:current-file-id state))]
         (rx/push! stream (ptk/data-event :app.main.data.workspace.tokens.correction/tokens-ready {}))
         (rx/error! answer (ex-info "Restore failed" {:type :internal}))
         ;; The rejection waits for the live file to be back
         (await (async/wait-for #(= 1 (count @rejected)) "the restore is rejected"))
         (t/is (empty? @resolved))
         (t/is (not (:restore-persisted (ex-data (first @rejected)))))
         (rx/dispose! sub))))))

(t/deftest ^:async a-plugin-restore-for-an-unopened-file-settles-on-the-rpc
  (let [stream (rx/subject)
        state  {:current-file-id (uuid/next) :workspace-load-id (uuid/next)}]
    (await
     (mock/with-mocks*
       {refs/persistence (atom {:status :saved})
        rp/cmd!          (mock/stub (fn [_ _] (rx/of nil)))}
       (let [{:keys [events resolved rejected sub]} (plugin-restore stream state (uuid/next))]
         (await (async/wait-for #(= [1] @resolved) "the restore RPC settles the promise"))
         (t/is (not-any? (ptk/type? ::versions/initialize-version) @events))
         (t/is (empty? @rejected))
         (rx/dispose! sub))))))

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
