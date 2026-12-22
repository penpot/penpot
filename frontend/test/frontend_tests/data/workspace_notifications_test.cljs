;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-notifications-test
  (:require
   [app.common.files.tokens :as cfo]
   [app.common.flags :as flags]
   [app.common.geom.point :as gpt]
   [app.common.geom.rect :as gpr]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as ctob]
   [app.common.types.tokens-status :as ctos]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.changes :as dch]
   [app.main.data.common :as dc]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.order :as porder]
   [app.main.data.websocket :as dws]
   [app.main.data.workspace :as-alias dw]
   [app.main.data.workspace.edition :as dwe]
   [app.main.data.workspace.layout :as dwly]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.notifications :as dwntf]
   [app.main.data.workspace.pages :as-alias dwpg]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.data.workspace.versions :as dwv]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.util.i18n :as i18n]
   [app.util.mouse :as mse]
   [app.util.websocket :as websocket]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [clojure.datafy :refer [datafy]]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.i18n :refer [tr-stub]]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp]
   [potok.v2.core :as ptk]))

(defn- file-change-msg
  [extra]
  (merge {:type :file-change
          :profile-id (uuid/next)
          :file-id (uuid/next)
          :session-id (uuid/next)
          :revn 1
          :vern 0
          :changes []}
         extra))

(defn- ^:async watch-file-change
  [msg]
  (let [events (atom [])
        state  {:current-file-id (:file-id msg)
                :files {(:file-id msg) {:data {} :revn 0 :vern 0 :is-shared true}}}]
    (await (async/observe (ptk/watch (dwntf/handle-file-change msg) state (rx/empty))
                          :on-next #(swap! events conj %)))
    (let [change (first @events)
          state  (ptk/update change state)]
      (await (async/observe (ptk/watch change state (rx/empty))
                            :on-next #(swap! events conj %))))
    @events))

(defn- ^:async shown-notice
  "The notification the watch of `event` shows on `state`."
  [event state]
  (let [events (atom [])]
    (await (async/observe (ptk/watch event state (rx/empty))
                          :on-next #(swap! events conj %)))
    (some #(when (= ::ntf/show (ptk/type %))
             (:notification (ptk/update % {})))
          @events)))

(t/deftest ^:async repaired-file-change-applies-and-notifies
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Original"))
                    (dwntf/handle-file-change
                     (file-change-msg {:file-id file-id :repaired true
                                       :changes [(thp/rename page-id shape-id "Repaired")]})))
         (await (async/wait-for-store store #(:notification @store) "the repair is announced"))
         (let [notice (:notification @store)]
           (t/is (= "Repaired" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= :info (:level notice)))
           (t/is (nil? (:timeout notice)) "the toast stays until the user closes it")
           (t/is (= dps/file-repaired-tag (:tag notice)))
           (t/is (= (i18n/tr "workspace.notifications.file-repair-complete") (:content notice)))
           (t/is (empty? (:links notice)) "No automatic backup is offered")))))))

;; Scenario: a save of the open file came back rejected and its notice is
;; still on screen when the backend repairs the file. The store holds one
;; toast. Proves: the repair notice tells both and keeps the report link.
(t/deftest ^:async a-repair-notice-keeps-a-rejection-notice-on-screen
  (let [link   {:label "report.txt" :callback identity}
        notice (await (shown-notice (dps/notify-repaired)
                                    {:notification {:content "rejected"
                                                    :tag dps/rejected-tag
                                                    :links [link]}}))]
    (t/is (= (i18n/tr "workspace.notifications.file-repair-complete-changes-undone")
             (:content notice)))
    (t/is (= :warning (:level notice)))
    (t/is (= dps/repaired-rejected-tag (:tag notice)))
    (t/is (= [link] (:links notice)))
    (t/is (nil? (:timeout notice)))))

(t/deftest a-repair-combines-with-the-consumer-rejection-without-replacing-the-library-notice
  (let [store (ptk/store {:state {:route {:data {:name :workspace}}}})
        link  {:label "report.txt" :callback identity}]
    (try
      (ptk/emit! store
                 (ntf/show {:type :toast :tag dps/rejected-tag :group ::dps/current-save-notice
                            :content "Consumer rejection" :links [link]})
                 (ntf/show {:type :toast :tag :persistence-library-save-rejected :content "Library rejection"})
                 (dps/notify-repaired))
      (let [[library repaired :as notices] (ntf/get-notifications @store)]
        (t/is (= 2 (count notices)))
        (t/is (= "Library rejection" (:content library)))
        (t/is (= dps/repaired-rejected-tag (:tag repaired)))
        (t/is (= [link] (:links repaired)))
        (t/is (nil? (:timeout repaired))))
      (finally (rx/dispose! store)))))

(t/deftest ^:async ordinary-file-change-does-not-notify
  (let [events (await (watch-file-change (file-change-msg {})))]
    (t/is (= ::dch/rebase-commits (ptk/type (first events))))
    (t/is (some (ptk/type? ::dwe/clear-removed-edition) events))
    (t/is (not-any? (ptk/type? ::dps/notify-repaired) events))))

(defn- library-change-msg
  [extra]
  (file-change-msg (merge {:type :library-change :modified-at (ct/now)} extra)))

(defn- library-color
  [id name]
  {:id id :name name :color "#224466" :opacity 1})

(defn- get-color-name
  [store file-id color-id]
  (get-in @store [:files file-id :data :colors color-id :name]))

(defn- get-file-reads
  [requests]
  (into [] (keep (fn [[command params]] (when (= command :get-file) (:id params)))) @requests))

(defn- websocket-message
  [msg]
  (ptk/data-event ::dws/message msg))

(defn- ^:async with-reconnect-subscription
  [{:keys [flags connected persist?] :or {flags #{:file-catch-up} connected true}} scenario]
  (let [team-id  (uuid/next)
        file-id  (uuid/next)
        load-id  (uuid/next)
        page-id  (uuid/next)
        shape-id (uuid/next)
        file     (with-meta {:id file-id :revn 0 :vern 0
                             :data (assoc (thp/file-data page-id shape-id "Original") :colors {})}
                   {::dps/fresh-file-read true})
        sent     (atom [])
        timers   (atom [])
        requests (atom [])
        response (rx/subject)
        open     (atom connected)
        socket   (reify websocket/IWebSocket
                   (-open? [_] @open)
                   (-send [_ message]
                     (when @open
                       (swap! sent conj (transit/decode-str message)))))
        store    (ptk/store {:state {:current-file-id file-id
                                     :current-page-id page-id
                                     :workspace-load-id load-id
                                     :profile-id (uuid/next)
                                     :session-id (uuid/next)
                                     :permissions {:can-edit true}
                                     :files {file-id file}
                                     :ws-conn socket}
                             :on-error #(t/is false (str %))})]
    (await
     (mock/with-mocks*
       {cf/flags     flags
        dws/ws-conn  (volatile! socket)
        st/ongoing-tasks (atom #{})
        rp/cmd!      (mock/stub (fn [command params]
                                  ;; Reconnect refreshes team permissions independently.
                                  (if (= :get-team command)
                                    (rx/of {:permissions {}})
                                    (do
                                      (swap! requests conj [command params])
                                      (rx/observe-on :async response)))))
        mw/ask!      (mock/stub (fn [_] (rx/empty)))
        rx/timer     (mock/stub (fn [_]
                                  (let [tick (rx/subject)]
                                    (swap! timers conj tick)
                                    (rx/observe-on :async tick))))}
       (try
         (when persist?
           (ptk/emit! store (dps/initialize-persistence)))
         (ptk/emit! store #(dps/file-base-loaded % file) (dwntf/initialize team-id file-id))
         (await (async/settle))
         (await (scenario {:store store :file-id file-id :team-id team-id
                           :page-id page-id :shape-id shape-id :response response
                           :sent sent :timers timers :open open :requests requests}))
         (finally
           (rx/dispose! store)
           (rx/end! response)))))))

(defn- file-subscriptions
  [sent]
  (filterv #(= :subscribe-file (:type %)) @sent))

(defn- ^:async open-websocket
  [{:keys [store open]}]
  (reset! open true)
  (ptk/emit! store (ptk/data-event ::dws/opened {}))
  (await (async/settle)))

(defn- ^:async deliver-ready
  [store topic subscription-id]
  (ptk/emit! store (websocket-message {:type :file-subscription-ready
                                       :topic topic
                                       :subscription-id subscription-id}))
  (await (async/settle)))

(defn- ^:async expire-ready-wait
  [timers attempt]
  (when-let [timer (get @timers attempt)]
    (rx/push! timer 0))
  (await (async/settle)))

(t/deftest ^:async file-invalidations-coalesce-without-catch-up-and-replay-pending-edits
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store file-id team-id page-id shape-id response requests]}]
       (let [msg     {:type :file-invalidated :file-id file-id :topic file-id :vern 0 :revn 1}
             pending {:file-id file-id :file-vern 0
                      :redo-changes [(thp/rename page-id shape-id "Pending")]}]
         (ptk/emit! store #(assoc-in % [:persistence :buffer] [pending])
                    (websocket-message (assoc msg :topic team-id :library-change true))
                    (websocket-message (assoc msg :vern 2))
                    (websocket-message (assoc msg :topic team-id))
                    (websocket-message (assoc msg :revn 0)))
         (await (async/settle))
         (t/is (empty? @requests))
         (ptk/emit! store (websocket-message msg) (websocket-message (assoc msg :revn 2)))
         (await (async/settle))
         (t/is (= [:get-file] (mapv first @requests)))
         (t/is (= "no-store" (::rp/cache (meta (second (first @requests))))))
         (rx/push! response {:id file-id :vern 0 :revn 1 :data (thp/file-data page-id shape-id "Behind")})
         (await (async/settle))
         (t/is (= 0 (get-in @store [:files file-id :revn])))
         (t/is (= [:get-file :get-file] (mapv first @requests)))
         (rx/push! response {:id file-id :vern 0 :revn 2 :data (thp/file-data page-id shape-id "Server")})
         (await (async/settle))
         (ptk/emit! store (websocket-message msg))
         (await (async/settle))
         (t/is (= 2 (get-in @store [:files file-id :revn])))
         (t/is (= "Pending" (thp/shape-name store file-id page-id shape-id)))
         (t/is (nil? (::modal/modal @store)))
         (t/is (= 2 (count @requests))))))))

(t/deftest ^:async team-invalidations-only-refresh-linked-libraries
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store file-id team-id page-id shape-id response requests]}]
       (let [lib-id (uuid/next)
             lib    {:id lib-id :vern 0 :revn 1 :data (thp/file-data page-id shape-id "Library")}
             msg    {:type :file-invalidated :file-id lib-id :topic team-id
                     :library-change true :vern 0 :revn 2}]
         (ptk/emit! store #(assoc-in % [:files lib-id] lib) (websocket-message msg))
         (await (async/settle))
         (t/is (empty? @requests))
         (ptk/emit! store #(assoc-in % [:files lib-id :library-of] file-id)
                    (websocket-message msg) (websocket-message msg))
         (await (async/settle))
         (t/is (= [[:get-file lib-id]] (mapv (fn [[cmd params]] [cmd (:id params)]) @requests)))
         (rx/push! response (assoc lib :revn 2 :data (thp/file-data page-id shape-id "Updated")))
         (await (async/settle))
         (t/is (= "Updated" (thp/shape-name store lib-id page-id shape-id)))
         (t/is (= file-id (get-in @store [:files lib-id :library-of])))
         (ptk/emit! store (websocket-message (assoc msg :vern 99 :revn 3)))
         (await (async/settle))
         (ptk/emit! store #(update-in % [:files lib-id] dissoc :library-of))
         (rx/push! response (assoc lib :vern 99 :revn 3))
         (await (async/settle))
         (t/is (= [lib-id lib-id] (get-file-reads requests)))
         (t/is (= 2 (get-in @store [:files lib-id :revn])))
         (t/is (nil? (get-in @store [:persistence :reconciliations lib-id])))
         (t/is (= "Original" (thp/shape-name store file-id page-id shape-id))))))))

(t/deftest ^:async a-library-notice-during-load-fetches-the-complete-missing-range
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id team-id page-id shape-id response requests]}]
       (let [load-id (:workspace-load-id @store)
             [library-id new-page new-shape color-id] (repeatedly 4 uuid/next)
             link-id [load-id (uuid/next)]
             scope   {:library-consumer file-id :load-id load-id :library-link-id link-id}
             before  (ct/inst 1000)
             after   (ct/inst 2000)
             color   (assoc (library-color color-id "Accent") :modified-at before)
             lib     (with-meta {:id library-id :vern 0 :revn 1 :synced-at before :modified-at before
                                 :data (assoc (thp/file-data page-id shape-id "Library")
                                              :id library-id :colors {color-id color})}
                       {::dps/fresh-file-read true ::dps/direct-file-read true})
             created (get-in (thp/file-data new-page new-shape "Created") [:pages-index new-page])
             row-2   {:id (uuid/next) :revn 2 :origin :system
                      :changes [{:type :patch-entry :section :pages-index :id new-page :op :create :value created}
                                {:type :patch-data :set {:pages [page-id new-page]}}]}
             row-3   {:id (uuid/next) :revn 3 :origin :system
                      :changes [{:type :patch-entry :page-id new-page :id new-shape :op :modify :set {:name "Renamed"}}
                                {:type :patch-entry :section :colors :id color-id :op :modify
                                 :set {:color "#ee0000" :modified-at after}}]}
             notice  {:type :library-revision :file-id library-id :topic team-id :vern 0 :revn 3}
             events  (atom [])
             sub     (rx/subs! #(swap! events conj (ptk/type %)) (ptk/input-stream store))]
         (try
           (ptk/emit! store #(-> %
                                 (assoc-in [:permissions :can-edit] true)
                                 (assoc-in [:files file-id :data :id] file-id)
                                 (assoc-in [:files file-id :data :pages-index page-id :objects shape-id :fills]
                                           [{:fill-color (:color color) :fill-opacity 1
                                             :fill-color-ref-file library-id :fill-color-ref-id color-id}]))
                      (dwl/libraries-fetched file-id load-id [{:id library-id :library-link-id link-id}])
                      (websocket-message notice))
           (await (async/settle))
           (t/is (empty? @requests) "an unloaded library does not request deltas")
           (ptk/emit! store (dps/linked-library-loaded scope lib))
           (await (async/wait-for #(seq @requests) "the authorized base resumes catch-up"))
           (t/is (= [[:get-file-changes {:file-id library-id :vern 0 :since 1}]] @requests))
           (rx/push! response {:head 3 :through 3 :vern 0 :head-modified-at after :rows [row-2 row-3]})
           (await (async/wait-for-store store #(= 3 (get-in @store [:files library-id :revn]))
                                        "install both rows in the linked library"))
           (await (async/wait-for #(some #{::dwl/notify-sync-file} @events) "reevaluate assets needing sync"))
           (let [installed (get-in @store [:files library-id])]
             (t/is (= "Renamed" (thp/shape-name store library-id new-page new-shape)))
             (t/is (= after (:modified-at installed)))
             (t/is (seq (dwl/assets-need-sync installed (get-in @store [:files file-id :data])))))
           (ptk/emit! store (websocket-message notice))
           (await (async/settle))
           (t/is (= [:get-file-changes] (mapv first @requests)))
           (t/is (= 0 (get-in @store [:persistence :file-order file-id :through])))
           (finally (rx/dispose! sub))))))))

(t/deftest ^:async the-library-opt-out-reads-the-file-with-the-noticed-minimum
  (await
   (with-reconnect-subscription
     {:flags (flags/parse flags/default [:disable-file-catch-up])}
     (^:async fn [{:keys [store file-id team-id page-id shape-id response requests]}]
       (let [library-id (uuid/next)
             load-id    (:workspace-load-id @store)
             link-id    [load-id (uuid/next)]
             scope      {:library-consumer file-id :load-id load-id :library-link-id link-id}
             library    (with-meta {:id library-id :vern 0 :revn 1
                                    :data (thp/file-data page-id shape-id "Old")}
                          {::dps/fresh-file-read true ::dps/direct-file-read true})
             notice     {:type :library-revision :file-id library-id :topic team-id :vern 0 :revn 3}]
         (ptk/emit! store (dwl/libraries-fetched file-id load-id [{:id library-id :library-link-id link-id}])
                    (dps/linked-library-loaded scope library)
                    (websocket-message notice))
         (await (async/wait-for #(seq @requests) "the opt-out starts a full read"))
         (t/is (= [:get-file] (mapv first @requests)))
         (t/is (= "no-store" (::rp/cache (meta (second (first @requests))))))
         (rx/push! response (assoc library :revn 2))
         (await (async/wait-for #(= 2 (count @requests)) "the first read is below the noticed minimum"))
         (t/is (= 1 (get-in @store [:files library-id :revn])))
         (t/is (= [:get-file :get-file] (mapv first @requests)))
         (rx/push! response (assoc library :revn 3 :data (thp/file-data page-id shape-id "Up to date")))
         (await (async/wait-for-store store #(= 3 (get-in @store [:files library-id :revn]))
                                      "the second read covers the notice"))
         (t/is (= "Up to date" (thp/shape-name store library-id page-id shape-id))))))))

(t/deftest ^:async only-reconnect-requests-a-file-subscription-ready
  (await
   (with-reconnect-subscription
     {:connected false}
     (^:async fn [{:keys [file-id team-id sent timers] :as fixture}]
       (t/is (empty? @sent) "the initial send could not reach a closed socket")
       (await (open-websocket fixture))
       (t/is (= [{:type :subscribe-file :file-id file-id}
                 {:type :subscribe-team :team-id team-id}]
                (mapv #(dissoc % :version)
                      (remove #(= :presence-update (:type %)) @sent))))
       (t/is (empty? @timers) "the first socket open does not start a catch-up")

       (await (open-websocket fixture))
       (t/is (uuid? (:subscription-id (peek (file-subscriptions sent)))))
       (t/is (= 2 (count (filter #(= :subscribe-team (:type %)) @sent))))
       (t/is (= 1 (count @timers)))))))

(t/deftest ^:async reconnect-waits-for-ready-to-read-missed-edits
  (await
   (with-reconnect-subscription
     {:flags (flags/parse flags/default)}
     (^:async fn [{:keys [store file-id team-id page-id shape-id response sent timers requests] :as fixture}]
       (await (open-websocket fixture))
       (let [subscription-id (:subscription-id (peek (file-subscriptions sent)))
             first-author    (uuid/next)
             color-id        (uuid/next)
             color           (assoc (library-color color-id "Peer color") :modified-at (ct/inst 2000))
             first-changes   [(thp/rename page-id shape-id "First missed edit")]
             last-changes    [{:type :patch-entry :section :colors :op :create :id color-id :value color}]
             seen            (atom [])
             sub             (->> (ptk/input-stream store)
                                  (rx/filter (ptk/type? ::dch/remote-changes-applied))
                                  (rx/subs! #(swap! seen conj @%)))]
         (try
           (t/is (uuid? subscription-id))
           (await (deliver-ready store team-id subscription-id))
           (await (deliver-ready store file-id (uuid/next)))
           (t/is (empty? @requests) "neither an unrelated topic nor an unrelated ID proves readiness")
           (await (deliver-ready store file-id subscription-id))
           (await (deliver-ready store file-id subscription-id))
           (await (expire-ready-wait timers 0))
           (t/is (= [[:get-file-changes {:file-id file-id :since 0 :vern 0}]] @requests))
           (t/is (= 2 (count (file-subscriptions sent))) "ready cancels the retry")
           (rx/push! response {:vern 0 :head 2 :through 2
                               :rows [{:id (uuid/next) :revn 1 :session-id first-author :changes first-changes}
                                      {:id (uuid/next) :revn 2 :origin :system :changes last-changes}]})
           (await (async/wait-for #(= 2 (count @seen)) "both accepted rows are published"))
           (t/is (= 2 (get-in @store [:files file-id :revn])))
           (t/is (= "First missed edit" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= color (get-in @store [:files file-id :data :colors color-id])))
           (t/is (= [{:file-id file-id :session-id first-author :source :remote :redo-changes first-changes}
                     {:file-id file-id :session-id nil :source :remote :redo-changes last-changes}]
                    @seen))
           (t/is (= [:get-file-changes] (mapv first @requests)))
           (finally
             (rx/dispose! sub))))))))

(t/deftest ^:async reconnect-recovers-a-missed-restore-with-pending-edits
  (await
   (with-reconnect-subscription
     {:flags #{:file-catch-up}}
     (^:async fn [{:keys [store file-id page-id shape-id response sent requests] :as fixture}]
       (let [pending {:file-id file-id :file-vern 0
                      :redo-changes [(thp/rename page-id shape-id "Pending")]
                      :undo-changes [(thp/rename page-id shape-id "Original")]}]
         (ptk/emit! store #(-> %
                               (assoc-in [:persistence :buffer] [pending])
                               (assoc-in [:files file-id :data :pages-index page-id :objects shape-id :name] "Pending")))
         (await (open-websocket fixture))
         (await (deliver-ready store file-id (:subscription-id (peek (file-subscriptions sent)))))
         (t/is (= [[:get-file-changes {:file-id file-id :since 0 :vern 0}]] @requests))
         (rx/push! response {:vern 1 :head 1 :status :unavailable :reason :base-mismatch})
         (await (async/wait-for #(= 2 (count @requests)) "the restore requires a full read"))
         (t/is (= [:get-file-changes :get-file] (mapv first @requests)))
         (t/is (= "Pending" (thp/shape-name store file-id page-id shape-id)))
         (rx/push! response {:id file-id :vern 1 :revn 1
                             :data (thp/file-data page-id shape-id "Restored")})
         (await (async/wait-for-store store #(= :file-restored (get-in @store [::modal/modal :type]))
                                      "the restored file is installed and announced"))
         (t/is (= 1 (get-in @store [:files file-id :vern])))
         (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id)))
         (t/is (true? (get-in @store [::modal/modal :props :unsaved])))
         (t/is (empty? (get-in @store [:persistence :buffer]))))))))

(t/deftest ^:async only-the-retry-id-can-prove-readiness-after-the-first-timeout
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id sent timers requests] :as fixture}]
       (await (open-websocket fixture))
       (await (expire-ready-wait timers 0))
       (let [[_ initial retry] (file-subscriptions sent)
             first-id          (:subscription-id initial)
             retry-id          (:subscription-id retry)]
         (t/is (and (uuid? first-id) (uuid? retry-id) (not= first-id retry-id)))
         (t/is (= 2 (count (filter #(= :subscribe-team (:type %)) @sent))) "only the file is retried")
         (await (deliver-ready store file-id first-id))
         (t/is (empty? @requests) "the first attempt already expired")
         (await (deliver-ready store file-id retry-id))
         (await (expire-ready-wait timers 1))
         (t/is (= [:get-file-changes] (mapv first @requests))))))))

(t/deftest ^:async reconnect-without-ready-falls-back-to-one-full-read
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id sent timers requests] :as fixture}]
       (await (open-websocket fixture))
       (await (expire-ready-wait timers 0))
       (t/is (empty? @requests) "only a subscription retry is allowed at the first timeout")
       (await (expire-ready-wait timers 1))
       (let [[_ initial retry] (file-subscriptions sent)]
         (t/is (uuid? (:subscription-id retry)))
         (await (deliver-ready store file-id (:subscription-id initial)))
         (await (deliver-ready store file-id (:subscription-id retry)))
         (await (expire-ready-wait timers 1))
         (t/is (= [file-id] (get-file-reads requests)))
         (t/is (= [:get-file] (mapv first @requests)))
         (t/is (= 3 (count (file-subscriptions sent))) "there is no third attempt")

         (await (open-websocket fixture))
         (t/is (= 4 (count (file-subscriptions sent))))
         (t/is (not= (:subscription-id retry) (:subscription-id (peek (file-subscriptions sent))))))))))

(t/deftest ^:async reopening-the-same-file-discards-the-old-ready-wait
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id team-id sent timers requests] :as fixture}]
       (await (open-websocket fixture))
       (let [old-id (:subscription-id (peek (file-subscriptions sent)))]
         (t/is (uuid? old-id))
         (ptk/emit! store #(assoc % :workspace-load-id (uuid/next))
                    (dwntf/initialize team-id file-id))
         (await (async/settle))
         (await (deliver-ready store file-id old-id))
         (await (expire-ready-wait timers 0))
         (t/is (empty? @requests))
         (t/is (= 3 (count (file-subscriptions sent))))
         (t/is (nil? (:subscription-id (peek (file-subscriptions sent))))))))))

(t/deftest ^:async a-second-reconnect-supersedes-the-ready-wait
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id sent timers requests] :as fixture}]
       (await (open-websocket fixture))
       (await (open-websocket fixture))
       (let [[_ earlier later] (file-subscriptions sent)]
         (t/is (and (uuid? (:subscription-id earlier)) (uuid? (:subscription-id later))))
         (t/is (not= (:subscription-id earlier) (:subscription-id later)))
         (await (deliver-ready store file-id (:subscription-id earlier)))
         (await (expire-ready-wait timers 0))
         (t/is (empty? @requests))
         (t/is (= 3 (count (file-subscriptions sent))) "the old timer cannot retry")
         (await (deliver-ready store file-id (:subscription-id later)))
         (t/is (= [:get-file-changes] (mapv first @requests))))))))

(t/deftest ^:async reconnect-with-catch-up-disabled-demands-one-fresh-file-read
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [file-id requests sent timers] :as fixture}]
       (await (open-websocket fixture))
       (await (open-websocket fixture))
       (t/is (= [file-id] (get-file-reads requests)))
       (t/is (= [:get-file] (mapv first @requests)))
       (t/is (= "no-store" (::rp/cache (meta (second (first @requests))))))
       (t/is (= 3 (count (file-subscriptions sent))))
       (t/is (not-any? :subscription-id (file-subscriptions sent)))
       (t/is (= 3 (count (filter #(= :subscribe-team (:type %)) @sent))))
       (t/is (empty? @timers))))))

(t/deftest ^:async reconnect-does-not-fetch-over-a-version-preview
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store requests sent] :as fixture}]
       (ptk/emit! store #(assoc-in % [:workspace-global :preview-id] (uuid/next)))
       (await (open-websocket fixture))
       (t/is (= 2 (count (file-subscriptions sent))))
       (t/is (empty? @requests))))))

(t/deftest ^:async reconnect-with-catch-up-disabled-waits-for-the-active-save
  (await
   (with-reconnect-subscription
     {:flags #{} :persist? true}
     (^:async fn [{:keys [store file-id page-id shape-id requests response] :as fixture}]
       (ptk/emit! store
                  (dch/commit-changes {:redo-changes [(thp/rename page-id shape-id "Local edit")]
                                       :undo-changes [(thp/rename page-id shape-id "Original")]}))
       (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer])) "the edit is buffered"))
       (ptk/emit! store ::dps/force-persist)
       (await (async/wait-for #(= [:update-file-v2] (mapv first @requests)) "the POST is in flight"))
       (await (open-websocket fixture))
       (await (open-websocket fixture))
       (t/is (= [:update-file-v2] (mapv first @requests)) "no read while the POST is in flight")
       (rx/push! response (thp/save-response 0))
       (await (async/wait-for #(seq (get-file-reads requests)) "the pending demand starts a full read"))
       (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))
       (rx/push! response {:id file-id :revn 1 :vern 0 :data (thp/file-data page-id shape-id "Local edit")})
       (await (async/wait-for-store store #(empty? (get-in @store [:persistence :reconciliations]))
                                    "the full read settles"))
       (t/is (= "Local edit" (thp/shape-name store file-id page-id shape-id)))))))

(t/deftest ^:async reconnect-and-retry-send-no-changes-version
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [sent timers store file-id requests] :as fixture}]
       (await (open-websocket fixture))
       (await (expire-ready-wait timers 0))
       (t/is (= {:subscribe-file 3 :subscribe-team 2}
                (frequencies (keep (comp #{:subscribe-file :subscribe-team} :type) @sent))))
       (t/is (not-any? #(contains? % :changes-version) @sent))
       (let [[_ first-attempt retry] (file-subscriptions sent)]
         (await (deliver-ready store file-id (:subscription-id first-attempt)))
         (t/is (empty? @requests))
         (await (deliver-ready store file-id (:subscription-id retry)))
         (t/is (= [[:get-file-changes {:file-id file-id :since 0 :vern 0}]]
                  @requests)))))))

(defn- system-change
  [{:keys [file-id page-id shape-id]}]
  {:type :file-change :topic file-id :file-id file-id :vern 0 :revn 1
   :origin :system :catch-up-verified true
   :revision-ids [(uuid/next)]
   :changes [{:type :patch-entry :page-id page-id :id shape-id :op :modify
              :set {:name "System"}}]})

(t/deftest ^:async live-system-and-human-changes-work-without-catch-up
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store sent requests response file-id page-id shape-id] :as fixture}]
       (await (open-websocket fixture))
       (t/is (= 2 (count (file-subscriptions sent))))
       (t/is (= 2 (count (filter #(= :subscribe-team (:type %)) @sent))))
       (t/is (not-any? #(contains? % :changes-version) @sent))
       (t/is (not-any? :subscription-id @sent))
       (t/is (= [file-id] (get-file-reads requests)))
       (t/is (= "no-store" (::rp/cache (meta (second (first @requests))))))
       (rx/push! response (get-in @store [:files file-id]))
       (await (async/wait-for-store store #(empty? (get-in @store [:persistence :reconciliations]))
                                    "the reconnect read installs the live base"))
       (let [system (system-change fixture)
             human  (-> system
                        (dissoc :origin)
                        (assoc :profile-id (uuid/next) :session-id (uuid/next)
                               :revn 2 :revision-ids [(uuid/next)])
                        (assoc-in [:changes 0 :set] {:opacity 0.25}))]
         (ptk/emit! store (websocket-message system) (websocket-message human))
         (await (async/settle))
         (t/is (= "System" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= 0.25 (thp/shape-attr store file-id page-id shape-id :opacity)))
         (t/is (= 2 (get-in @store [:files file-id :revn])))
         (t/is (= [:get-file] (mapv first @requests)) "the live deltas do not require another read"))))))

(t/deftest ^:async an-ambiguous-author-invalidates-without-ending-the-subscription
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store file-id requests response page-id shape-id] :as fixture}]
       (let [message (system-change fixture)
             file    (get-in @store [:files file-id])]
         (ptk/emit! store (websocket-message (assoc message :session-id (uuid/next))))
         (await (async/settle))
         (t/is (= "Original" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [file-id] (get-file-reads requests)))
         (rx/push! response (assoc file :revn 1))
         (await (async/settle))
         (ptk/emit! store (websocket-message (assoc message :revn 2 :revision-ids [(uuid/next)])))
         (await (async/settle))
         (t/is (= "System" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= 2 (get-in @store [:files file-id :revn]))))))))

(t/deftest ^:async an-opening-replaced-between-delivery-and-rebase-keeps-its-own-base
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id] :as fixture}]
       (let [event  (dwntf/handle-file-change (system-change fixture))
             rebase (atom nil)
             state  (assoc @store :workspace-load-id (uuid/next))]
         (await (async/observe (ptk/watch event @store (rx/empty))
                               :on-next #(reset! rebase %)))
         (t/is (ptk/type? ::dch/rebase-commits @rebase))
         (t/is (= (get-in state [:files file-id])
                  (get-in (ptk/update @rebase state) [:files file-id]))))))))

(t/deftest ^:async a-replaced-opening-cannot-apply-a-delayed-file-or-library-change
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id team-id requests] :as fixture}]
       (let [library-id (uuid/next)
             library    (assoc (get-in @store [:files file-id]) :id library-id :library-of file-id)
             message    (system-change fixture)
             team-copy  (assoc message :type :library-change :topic team-id
                               :file-id library-id :modified-at (ct/now))]
         (ptk/emit! store #(-> %
                               (assoc-in [:files library-id] library)
                               (dps/file-base-loaded library))
                    (websocket-message (assoc message :topic team-id))
                    (websocket-message (assoc team-copy :topic file-id))
                    #(assoc % :workspace-load-id (uuid/next))
                    (websocket-message message)
                    (websocket-message team-copy)
                    (websocket-message {:type :file-restored :topic file-id :file-id file-id
                                        :vern 1 :revn 2}))
         (await (async/settle))
         (t/is (= 0 (get-in @store [:files file-id :revn]) (get-in @store [:files library-id :revn])))
         (t/is (empty? @requests)))))))

(t/deftest ^:async resolved-library-changes-require-the-live-link
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id team-id requests] :as fixture}]
       (let [library-id (uuid/next)
             color-id   (uuid/next)
             library    (-> (get-in @store [:files file-id])
                            (assoc :id library-id)
                            (assoc-in [:data :colors color-id] (library-color color-id "Original")))
             message    (assoc (system-change fixture) :type :library-change :topic team-id
                               :file-id library-id :modified-at (ct/now)
                               :changes [{:type :patch-entry :section :colors :id color-id
                                          :op :modify :set {:name "Library"}}])]
         (ptk/emit! store #(-> %
                               (assoc-in [:files library-id] library)
                               (dps/file-base-loaded library))
                    (websocket-message message))
         (await (async/settle))
         (t/is (= "Original" (get-color-name store library-id color-id)))
         (ptk/emit! store #(assoc-in % [:files library-id :library-of] file-id)
                    (websocket-message message))
         (await (async/settle))
         (t/is (= "Library" (get-color-name store library-id color-id)))
         (t/is (not (porder/proven-base? (get-in @store [:persistence :file-order library-id]) 1)))
         (t/is (= 0 (get-in @store [:files file-id :revn])))
         (t/is (empty? @requests)))))))

(t/deftest ^:async a-resolved-library-gap-cannot-install-after-unlinking
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id team-id requests response] :as fixture}]
       (let [id      (uuid/next)
             library (assoc (get-in @store [:files file-id]) :id id :library-of file-id)
             message (assoc (system-change fixture) :type :library-change :topic team-id
                            :file-id id :modified-at (ct/now) :revn 3)]
         (ptk/emit! store #(-> %
                               (assoc-in [:files id] library)
                               (dps/file-base-loaded library))
                    (websocket-message message))
         (await (async/settle))
         (t/is (= [id] (get-file-reads requests)))
         (ptk/emit! store #(update-in % [:files id] dissoc :library-of))
         (rx/push! response (assoc library :revn 3))
         (await (async/settle))
         (t/is (= 0 (get-in @store [:files id :revn])))
         (t/is (nil? (get-in @store [:files id :library-of])))
         (t/is (nil? (get-in @store [:persistence :reconciliations id]))))))))

(t/deftest resolved-changes-require-a-single-row-and-an-unambiguous-author
  (let [msg (file-change-msg {:revision-ids [(uuid/next)]
                              :changes [{:type :patch-data :set {:options {}}}]})
        lib (assoc msg :type :library-change :modified-at (ct/now))]
    (t/is (ptk/type? ::dwntf/handle-library-change (dwntf/handle-library-change lib)))
    (t/is (thrown? js/Error (dwntf/handle-file-change (assoc msg :origin :system))))
    (t/is (thrown? js/Error (dwntf/handle-file-change (dissoc msg :revision-ids))))
    (t/is (thrown? js/Error (dwntf/handle-file-change (update msg :revision-ids conj (uuid/next)))))
    (t/is (thrown? js/Error (dwntf/handle-library-change (dissoc lib :modified-at))))
    (t/is (thrown? js/Error (dwntf/handle-library-change (dissoc lib :vern))))))

(defn- library-effect?
  [event]
  (contains? #{::dwl/library-change-effects ::dwl/notify-sync-file
               ::dwtp/propagate-workspace-tokens}
             (ptk/type event)))

(defn- put-linked-library
  [state library]
  (-> state
      (assoc-in [:files (:id library)] (assoc library :library-of (:current-file-id state)))
      (dps/file-base-loaded library)))

(t/deftest ^:async obsolete-library-effects-cannot-cancel-a-current-links-thumbnail-refresh
  (let [[file-id library-id load-id] (repeatedly 3 uuid/next)
        current-link [load-id (uuid/next)]
        former-link  [load-id (uuid/next)]
        state        {:current-file-id file-id :workspace-load-id load-id
                      :files {file-id {:vern 0 :data {}}
                              library-id {:vern 0 :library-of file-id :library-link-id current-link}}}
        effects      (ptk/event ::dwl/recovered-changes
                                {:file-id file-id :load-id load-id :vern 0
                                 :library-id library-id :library-vern 0
                                 :library-consumer file-id :library-link-id former-link
                                 :thumbnails true :tokens true})
        emitted      (atom [])]
    (await (async/observe (ptk/watch effects state (rx/empty)) :on-next #(swap! emitted conj %)))
    (t/is (empty? @emitted))))

(defn- library-invalidation
  [team-id file-id vern revn]
  {:type :file-invalidated :topic team-id :file-id file-id
   :vern vern :revn revn :library-change true})

(defn- ^:async retry-reconciliation
  [store]
  (let [notice (some #(when (= :persistence-reconciliation-failed (:tag %)) %)
                     (ntf/get-notifications @store))
        retry  (get-in notice [:links 0 :callback])]
    (t/is (fn? retry) "the failed read offers Retry")
    (when retry
      (await (mock/with-mocks*
               {st/emit! (fn
                           ([event] (ptk/emit! store event))
                           ([event & events] (apply ptk/emit! store event events)))}
               (retry)
               (await (async/settle)))))))

(defn- with-library-save-race
  [read-first f & [{:keys [buffer-only library-only]}]]
  (let [read-answer (rx/subject)
        lib-answer  (rx/subject)
        file-answer (rx/subject)
        library-id  (uuid/next)
        answer      (fn [subject]
                      (->> subject
                           (rx/take 1)
                           (rx/observe-on :async)
                           (rx/mapcat #(if (instance? js/Error %)
                                         (rx/throw %)
                                         (rx/of %)))))]
    (thp/with-persistence
      (^:async fn [{:keys [store file-id requests] :as fixture}]
        (let [load-id   (uuid/next)
              page-id   (uuid/next)
              shape-id  (uuid/next)
              lib-page  (uuid/next)
              lib-shape (uuid/next)
              file      {:id file-id :revn 0 :vern 0 :data (thp/file-data page-id shape-id "Consumer")}
              library   {:id library-id :name "Shared library" :revn 5 :vern 0
                         :data (thp/file-data lib-page lib-shape "Library")}
              group     (uuid/next)
              edit      (fn [file page shape from to]
                          (dch/commit {:file-id (:id file) :file-vern (:vern file) :file-revn (:revn file)
                                       :undo-group group
                                       :redo-changes [(thp/rename page shape to)]
                                       :undo-changes [(thp/rename page shape from)]}))
              lib-edit  (edit library lib-page lib-shape "Library" "Edited library")
              file-edit (edit file page-id shape-id "Consumer" "Edited consumer")
              notice    (fn [vern revn]
                          (dps/reconcile-invalidated-file
                           {:file-id library-id :vern vern :revn revn :library-change true}
                           load-id))
              calls     #(filterv (comp #{:get-file :update-file-v2} first) @requests)
              acks      (atom [])
              sub       (->> (ptk/input-stream store)
                             (rx/filter (ptk/type? ::dps/commit-persisted))
                             (rx/subs! #(swap! acks conj (:id @%))))]
          (try
            (ptk/emit! store #(-> %
                                  (assoc :workspace-load-id load-id :current-page-id page-id)
                                  (assoc-in [:files file-id] file)
                                  (dps/file-base-loaded file)
                                  (put-linked-library library)))
            (when read-first
              (ptk/emit! store (notice 19 7)))
            (ptk/emit! store lib-edit)
            (when-not library-only
              (ptk/emit! store file-edit))
            (when-not buffer-only
              (ptk/emit! store ::dps/force-persist))
            (await (async/settle))
            (await (f (assoc fixture :library library :calls calls :notice notice :acks acks
                             :load-id load-id :page-id page-id :shape-id shape-id
                             :lib-edit @lib-edit :file-edit @file-edit
                             :later-edit #(edit library lib-page lib-shape "Edited library" %)
                             :read-answer read-answer :lib-answer lib-answer :file-answer file-answer)))
            (finally (rx/dispose! sub)))))
      (fn [cmd params]
        (case cmd
          :get-file              (answer read-answer)
          :update-file-v2        (answer (if (= library-id (:id params)) lib-answer file-answer))
          :unlink-file-from-library (rx/of nil)
          :get-file-libraries    (rx/of [])
          (rx/empty))))))

(defn- ^:async expect-library-save-to-drain
  [{:keys [store library file-id calls lib-edit file-edit acks lib-answer file-answer]}]
  (let [library-id (:id library)]
    (t/is (nil? (get-in @store [:persistence :reconciliations library-id])))
    (t/is (= [:get-file :update-file-v2] (mapv first (calls)))
          "closing the read wakes the head, not its successor")
    (t/is (= [(:id lib-edit) (:id file-edit)] (vec (get-in @store [:persistence :queue]))))
    (t/is (empty? @acks) "a closed read is not a save acknowledgement")
    (when-let [[_ params] (second (calls))]
      (t/is (= [library-id 0 (:id lib-edit) (:redo-changes lib-edit)]
               [(:id params) (:vern params) (get-in params [:commits 0 :commit-id])
                (get-in params [:commits 0 :changes])]))
      (rx/push! lib-answer (thp/save-response 5))
      (await (async/settle))
      (t/is (= [library-id library-id file-id] (mapv (comp :id second) (calls))))
      (rx/push! file-answer (thp/save-response 0))
      (await (async/settle))
      (t/is (= [(:id lib-edit) (:id file-edit)] @acks))
      (t/is (= :saved (get-in @store [:persistence :status])))
      (t/is (empty? (get-in @store [:persistence :queue]))))))

(t/deftest ^:async unlinking-during-a-library-read-unblocks-the-unattempted-save
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store library file-id calls read-answer] :as fixture}]
       (t/is (= [:get-file] (mapv first (calls))))
       (ptk/emit! store (dwl/unlink-file-from-library file-id (:id library)))
       (rx/push! read-answer (assoc library :vern 19 :revn 7))
       (await (async/settle))
       (t/is (nil? (get-in @store [:files (:id library)])))
       (await (expect-library-save-to-drain fixture))))))

(t/deftest ^:async unlinking-before-library-read-retry-unblocks-the-unattempted-save
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store library file-id calls read-answer] :as fixture}]
       (t/is (= [:get-file] (mapv first (calls))))
       (rx/push! read-answer (ex-info "Network failure" {:type :network}))
       (await (async/settle))
       (ptk/emit! store (dwl/unlink-file-from-library file-id (:id library)))
       (await (retry-reconciliation store))
       (t/is (nil? (get-in @store [:files (:id library)])))
       (await (expect-library-save-to-drain fixture))))))

(t/deftest ^:async library-read-not-found-leaves-the-unattempted-save-for-the-server
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store library calls read-answer] :as fixture}]
       (t/is (= [:get-file] (mapv first (calls))))
       (rx/push! read-answer (ex-info "Library unavailable" {:type :not-found}))
       (await (async/settle))
       (t/is (= 0 (get-in @store [:files (:id library) :vern])))
       (await (expect-library-save-to-drain fixture))))))

(defn- ^:async check-library-read-and-backoff
  [timer-first]
  (let [backoff (rx/subject)]
    (await
     (mock/with-mocks*
       {rx/timer (mock/stub (fn [ms] (if (= 2000 ms) backoff (rx/subject))))}
       (await
        (with-library-save-race
          false
          (^:async fn [{:keys [store library calls lib-answer read-answer]}]
            (rx/push! lib-answer (ex-info "Rate limited before writing" {:type :rate-limit}))
            (await (async/settle))
            (let [token (get-in @store [:persistence :retry-token])]
              (ptk/emit! store (#'dps/reconcile-file (:id library) {}))
              (await (async/settle))
              (when timer-first
                (rx/push! backoff :tick)
                (await (async/settle)))
              (t/is (= [:update-file-v2 :get-file] (mapv first (calls))))
              (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
              (await (async/settle))
              (when-not timer-first
                (t/is (= [:update-file-v2 :get-file] (mapv first (calls))) "respect the active backoff")
                (rx/push! backoff :tick)
                (await (async/settle)))
              (t/is (= [:update-file-v2 :get-file :update-file-v2] (mapv first (calls))))
              (t/is (= token (get-in @store [:persistence :retry-token])))
              (t/is (= 1 (get-in @store [:persistence :attempts])))
              (t/is (= (:commits (second (first (calls)))) (:commits (second (peek (calls))))))))))))))

(t/deftest ^:async a-closed-library-read-does-not-bypass-an-active-backoff
  (await (check-library-read-and-backoff false)))

(t/deftest ^:async a-closed-library-read-wakes-an-expired-backoff-once
  (await (check-library-read-and-backoff true)))

(defn- restore-conflict
  [revn]
  (ex-info "A different version was restored"
           {:type :validation :code :vern-conflict :context {:stored-revn revn}}))

(defn- ^:async expect-rejection-to-release-consumer
  ([fixture] (expect-rejection-to-release-consumer fixture 1))
  ([{:keys [store library file-id file-edit calls acks file-answer tasks]} library-attempts]
   (let [posts #(into [] (comp (filter (comp #{:update-file-v2} first)) (map (comp :id second))) (calls))]
     (t/is (= file-id (peek (posts))) "the consumer sends without waiting for a library read")
     (t/is (empty? (get-in @store [:persistence :saved])) "the rejected shared group is not saved")
     (t/is (empty? @acks))
     (when (= file-id (peek (posts)))
       (t/is (contains? @tasks :persistence) "the consumer's queued edit still needs protection")
       (rx/push! file-answer (thp/save-response 0))
       (await (async/settle))
       (t/is (= [(:id file-edit)] @acks))
       (t/is (= :saved (get-in @store [:persistence :status])))
       (t/is (= library-attempts (count (filter #{(:id library)} (posts)))))))))

(t/deftest ^:async a-library-save-conflict-recovers-only-the-library
  (let [global-events (atom [])]
    (await
     (mock/with-mocks*
       {st/emit! (fn
                   ([event] (swap! global-events conj event))
                   ([event & events] (swap! global-events into (cons event events))))
        i18n/tr tr-stub}
       (await
        (with-library-save-race
          false
          (^:async fn [{:keys [store library file-id load-id page-id shape-id calls notice read-answer lib-answer]
                        :as fixture}]
            (t/is (= [:update-file-v2] (mapv first (calls))))
            (ptk/emit! store (notice 19 7))
            (await (async/settle))
            (t/is (= [:update-file-v2] (mapv first (calls))) "the in-flight POST owns the outcome")
            (rx/push! lib-answer (restore-conflict 7))
            (await (async/settle))
            (t/is (not-any? (ptk/type? ::dw/reload-current-file) @global-events))
            (let [reads (filterv #(= :get-file (first %)) (calls))]
              (t/is (= [[(:id library) "no-store"]]
                       (mapv (fn [[_ params]] [(:id params) (::rp/cache (meta params))]) reads)))
              (await (expect-rejection-to-release-consumer fixture))
              (t/is (= (tr-stub "errors.save-library-restored-in-file" "Shared library")
                       (get-in @store [:notification :content])))
              (t/is (= [file-id load-id page-id]
                       ((juxt :current-file-id :workspace-load-id :current-page-id) @store)))
              (t/is (= "Edited consumer" (thp/shape-name store file-id page-id shape-id)))
              (t/is (nil? (::modal/modal @store)))
              (when (seq reads)
                (ptk/emit! store (notice 20 8))
                (rx/push! read-answer (assoc library :vern 20 :revn 8))
                (await (async/settle))
                (t/is (= 20 (get-in @store [:files (:id library) :vern])))
                (t/is (= file-id (get-in @store [:files (:id library) :library-of]))))))))))))

(t/deftest ^:async a-library-save-conflict-requires-the-server-revision-without-an-invalidation
  (await
   (with-library-save-race
     false
     (^:async fn [{:keys [store library calls read-answer lib-answer] :as fixture}]
       (rx/push! lib-answer (restore-conflict 8))
       (await (async/settle))
       (let [library-id (:id library)
             reads      #(get-file-reads (atom (calls)))]
         (t/is (= [library-id] (reads)))
         (await (expect-rejection-to-release-consumer fixture))
         (when (seq (reads))
           (rx/push! read-answer (assoc library :vern 19 :revn 7))
           (await (async/settle))
           (t/is (= 0 (get-in @store [:files library-id :vern])))
           (await (retry-reconciliation store))
           (rx/push! read-answer (assoc library :vern 0 :revn 8))
           (await (async/settle))
           (t/is (= 5 (get-in @store [:files library-id :revn])) "the rejected version is not a recovery")
           (await (retry-reconciliation store))
           (rx/push! read-answer (assoc library :vern 19 :revn 8))
           (await (async/settle))
           (t/is (= 19 (get-in @store [:files library-id :vern])))))))))

(t/deftest ^:async an-unavailable-library-post-after-a-terminal-read-releases-the-consumer
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store calls read-answer lib-answer] :as fixture}]
       (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
       (await (async/settle))
       (t/is (= [:get-file :update-file-v2] (mapv first (calls))))
       (ptk/emit! store #(assoc % :route {:data {:name :workspace}})
                  (ntf/show {:type :toast :level :error :tag dps/rejected-tag :content "Consumer warning"}))
       (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
       (await (async/settle))
       (await (expect-rejection-to-release-consumer fixture))
       (t/is (= [dps/rejected-tag :persistence-library-save-rejected]
                (mapv :tag (ntf/get-notifications @store))))
       (ptk/emit! store (ntf/hide :tag dps/rejected-tag))
       (await (async/settle))
       (t/is (= [:persistence-library-save-rejected] (mapv :tag (ntf/get-notifications @store))))))))

(t/deftest ^:async a-detached-library-post-not-found-releases-the-consumer-without-a-read
  (await
   (with-library-save-race
     false
     (^:async fn [{:keys [store library file-id calls lib-answer] :as fixture}]
       (t/is (= [:update-file-v2] (mapv first (calls))))
       (ptk/emit! store (dwl/unlink-file-from-library file-id (:id library)))
       (await (async/settle))
       (t/is (= [:update-file-v2] (mapv first (calls))) "unlink does not cancel or duplicate the POST")
       (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
       (await (async/settle))
       (await (expect-rejection-to-release-consumer fixture))
       (t/is (empty? (filter #(= :get-file (first %)) (calls))))
       (t/is (= :persistence-library-save-rejected (get-in @store [:notification :tag])))))))

(t/deftest ^:async an-unlinked-library-conflict-does-not-read-or-reload
  (await
   (with-library-save-race
     false
     (^:async fn [{:keys [store library file-id calls lib-answer] :as fixture}]
       (ptk/emit! store (dwl/unlink-file-from-library file-id (:id library)))
       (await (async/settle))
       (rx/push! lib-answer (restore-conflict 9))
       (await (async/settle))
       (await (expect-rejection-to-release-consumer fixture))
       (t/is (empty? (filter #(= :get-file (first %)) (calls))))
       (t/is (= :persistence-library-save-rejected (get-in @store [:notification :tag])))))))

(defn- check-consumer-retry-after-library-rejection
  [cause]
  (with-library-save-race
    false
    (^:async fn [{:keys [store file-id library calls load-id lib-answer read-answer
                         file-answer acks file-edit]}]
      (let [file       (get-in @store [:files file-id])
            notice     #(some (fn [n] (when (= % (:tag n)) n)) (ntf/get-notifications @store))
            retry-tag  :persistence-reconciliation-failed
            reject-tag :persistence-library-save-rejected]
        (ptk/emit! store #(assoc % :route {:data {:name :workspace}})
                   (dps/reconcile-invalidated-file {:file-id file-id :vern 0 :revn 1} load-id))
        (await (async/settle))
        (rx/push! read-answer (ex-info "Read failed" {:type :network}))
        (await (async/settle))
        (t/is (some? (notice retry-tag)))
        (ptk/emit! store (ntf/info "First") (ntf/info "Second") (ntf/info "Third")
                   (dwl/unlink-file-from-library file-id (:id library)))
        (await (async/settle))
        (rx/push! lib-answer cause)
        (await (async/settle))
        (t/is (= 4 (count (ntf/get-notifications @store))))
        (t/is (some? (notice retry-tag)))
        (t/is (some? (notice reject-tag)))
        (t/is (= [(:id library) file-id] (mapv (comp :id second) (calls))))
        (t/is (empty? @acks))
        (ptk/emit! store (ntf/hide :id (::ntf/id (notice reject-tag))))
        (await (retry-reconciliation store))
        (t/is (= [(:id library) file-id file-id] (mapv (comp :id second) (calls))))
        (rx/push! read-answer (assoc file :revn 1))
        (await (async/settle))
        (t/is (= [:update-file-v2 :get-file :get-file :update-file-v2] (mapv first (calls))))
        (rx/push! file-answer (thp/save-response 1))
        (await (async/settle))
        (t/is (= [(:id file-edit)] @acks))
        (t/is (= :saved (get-in @store [:persistence :status])))
        (t/is (nil? (notice retry-tag)))
        (t/is (= ["Second" "Third"] (mapv :content (ntf/get-notifications @store))))))))

(t/deftest ^:async the-consumer-retry-remains-available-after-library-not-found
  (await (check-consumer-retry-after-library-rejection (ex-info "Library unavailable" {:type :not-found}))))

(t/deftest ^:async the-consumer-retry-remains-available-after-a-detached-library-conflict
  (await (check-consumer-retry-after-library-rejection (restore-conflict 6))))

(t/deftest ^:async a-library-edit-buffered-before-unlinking-does-not-reload-the-consumer
  (let [global-events (atom [])]
    (await
     (mock/with-mocks*
       {st/emit! (fn
                   ([event] (swap! global-events conj event))
                   ([event & events] (swap! global-events into (cons event events))))
        i18n/tr tr-stub}
       (await
        (with-library-save-race
          false
          (^:async fn [{:keys [store library file-id calls lib-answer lib-edit] :as fixture}]
            (t/is (= (:id lib-edit) (get-in @store [:persistence :buffer 0 :id])))
            (t/is (empty? (calls)))
            (ptk/emit! store (dwl/unlink-file-from-library file-id (:id library)))
            (await (async/wait-for-store store #(nil? (get-in @store [:files (:id library)]))
                                         "the library is unlinked before the flush"))
            (ptk/emit! store ::dps/force-persist)
            (await (async/settle))
            (t/is (= [(:id lib-edit)]
                     (mapv :commit-id (get-in (first (calls)) [1 :commits]))))
            (rx/push! lib-answer (restore-conflict 9))
            (await (async/settle))
            (await (expect-rejection-to-release-consumer fixture))
            (t/is (= [:update-file-v2 :update-file-v2] (mapv first (calls))))
            (t/is (not-any? (ptk/type? ::dw/reload-current-file) @global-events)))
          {:buffer-only true}))))))

(t/deftest ^:async a-terminal-library-read-before-the-flush-releases-a-rejected-save
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store library calls read-answer lib-answer lib-edit] :as fixture}]
       (t/is (= (:id lib-edit) (get-in @store [:persistence :buffer 0 :id])))
       (t/is (= [:get-file] (mapv first (calls))))
       (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
       (await (async/wait-for-store store #(nil? (get-in @store [:persistence :reconciliations (:id library)]))
                                    "the read ends while the edit is buffered"))
       (t/is (= [:get-file] (mapv first (calls))) "the read alone does not send or release the edit")
       (ptk/emit! store ::dps/force-persist)
       (await (async/settle))
       (t/is (= [:get-file :update-file-v2] (mapv first (calls))))
       (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
       (await (async/settle))
       (await (expect-rejection-to-release-consumer fixture)))
     {:buffer-only true})))

(t/deftest ^:async an-accepted-library-save-after-a-terminal-read-still-confirms-the-edit
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store read-answer] :as fixture}]
       (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
       (await (async/settle))
       (ptk/emit! store ::dps/force-persist)
       (await (async/settle))
       (await (expect-library-save-to-drain fixture)))
     {:buffer-only true})))

(t/deftest ^:async terminal-library-read-evidence-does-not-apply-to-later-edits-in-the-same-flush
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store file-id library calls acks lib-edit file-edit
                          later-edit read-answer lib-answer file-answer]}]
       (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
       (await (async/settle))
       (let [late-lib (later-edit "Later library edit")
             posts    #(into [] (comp (filter (comp #{:update-file-v2} first)) (map second)) (calls))
             payload  (fn [edit]
                        {:commit-id (:id edit) :base-revn (:base-revn edit)
                         :undo-group (:undo-group edit) :tags [] :changes (:redo-changes edit)})
             expected [[(:id library) 0 [(payload lib-edit)]]
                       [file-id 0 [(payload file-edit)]]
                       [(:id library) 0 [(payload @late-lib)]]]]
         (ptk/emit! store late-lib ::dps/force-persist)
         (await (async/settle))
         (t/is (= (subvec expected 0 1) (mapv (juxt :id :vern :commits) (posts))))
         (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
         (await (async/settle))
         (t/is (= (subvec expected 0 2) (mapv (juxt :id :vern :commits) (posts))))
         (rx/push! file-answer (thp/save-response 0))
         (await (async/settle))
         (t/is (= expected (mapv (juxt :id :vern :commits) (posts))))
         (rx/push! lib-answer (ex-info "Later library save unavailable" {:type :not-found}))
         (await (async/settle))
         (t/is (= :error (get-in @store [:persistence :status])) "the later POST follows ordinary failure handling")
         (t/is (= [(:id @late-lib)] (vec (get-in @store [:persistence :queue]))))
         (t/is (= file-id (get-in @store [:files (:id library) :library-of])))
         (t/is (= [(:id file-edit)] @acks))))
     {:buffer-only true})))

(t/deftest ^:async a-terminal-read-between-flush-selection-and-append-keeps-its-evidence
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store library calls acks lib-edit later-edit read-answer lib-answer tasks]}]
       (let [appends (atom [])
             late-lib (later-edit "Not in the selected flush")]
         (await (async/observe (ptk/watch (#'dps/flush-buffer) @store (ptk/input-stream store))
                               :on-next #(swap! appends conj %)))
         (t/is (seq @appends))
         (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
         (await (async/settle))
         (ptk/emit! store late-lib)
         (apply ptk/emit! store @appends)
         (await (async/settle))
         (t/is (= [(:id lib-edit)] (mapv :commit-id (get-in (second (calls)) [1 :commits]))))
         (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
         (await (async/settle))
         (t/is (empty? (get-in @store [:persistence :queue])))
         (t/is (= [(:id @late-lib)] (mapv :id (get-in @store [:persistence :buffer]))))
         (t/is (contains? @tasks :persistence) "a buffered edit still needs protection")
         (t/is (= [(:id library) (:id library)] (mapv (comp :id second) (calls))))
         (t/is (empty? @acks))))
     {:buffer-only true :library-only true})))

(t/deftest ^:async a-buffered-library-edit-does-not-carry-terminal-read-evidence-to-a-new-opening
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store library file-id calls acks lib-edit read-answer lib-answer]}]
       (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
       (await (async/settle))
       (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)) ::dps/force-persist)
       (await (async/settle))
       (t/is (= [:get-file :update-file-v2] (mapv first (calls))))
       (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
       (await (async/settle))
       (t/is (= :error (get-in @store [:persistence :status])))
       (t/is (= (:id lib-edit) (peek (get-in @store [:persistence :queue]))))
       (t/is (= file-id (get-in @store [:files (:id library) :library-of])))
       (t/is (empty? @acks)))
     {:buffer-only true})))

(t/deftest ^:async a-stale-library-read-token-does-not-mark-buffered-edits
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store library calls acks lib-edit read-answer lib-answer]}]
       (let [path [:persistence :reconciliations (:id library)]]
         ;; Supersede the first request while preserving the live demand.
         (ptk/emit! store #(update-in % path assoc :token (uuid/next) :loading false))
         (rx/push! read-answer (ex-info "Old library read unavailable" {:type :not-found}))
         (await (async/settle))
         (t/is (some? (get-in @store path)))
         (ptk/emit! store (#'dps/reconcile-file (:id library) {:retry true}))
         (await (async/settle))
         (rx/push! read-answer (assoc library :revn 7))
         (await (async/settle))
         (ptk/emit! store ::dps/force-persist)
         (await (async/settle))
         (t/is (= [:get-file :get-file :update-file-v2] (mapv first (calls))))
         (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
         (await (async/settle))
         (t/is (= :error (get-in @store [:persistence :status])))
         (t/is (= (:id lib-edit) (peek (get-in @store [:persistence :queue]))))
         (t/is (empty? @acks))))
     {:buffer-only true})))

(t/deftest ^:async rejecting-the-only-library-edit-releases-the-leave-page-guard
  (await
   (with-library-save-race
     true
     (^:async fn [{:keys [store library calls acks read-answer lib-answer tasks]}]
       (swap! tasks conj :reflow)
       (t/is (contains? @tasks :persistence))
       (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
       (await (async/settle))
       (t/is (= [:get-file :update-file-v2] (mapv first (calls))))
       (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
       (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                    "the rejected head leaves the save queue empty"))
       (await (async/settle))
       (t/is (empty? (get-in @store [:persistence :queue])))
       (t/is (= #{:reflow} @tasks))
       (t/is (empty? @acks))
       (t/is (= [(:id library) (:id library)] (mapv (comp :id second) (calls)))))
     {:library-only true})))

(t/deftest ^:async the-rejection-from-a-superseded-library-attempt-does-not-release-the-head
  (await
   (with-library-save-race
     false
     (^:async fn [{:keys [store lib-edit calls acks lib-answer]}]
       (let [new-attempt (uuid/next)
             path        [:persistence :index (:id lib-edit) ::dps/request-id]]
         (ptk/emit! store #(assoc-in % path new-attempt))
         (rx/push! lib-answer (restore-conflict 9))
         (await (async/settle))
         (t/is (= new-attempt (get-in @store path)))
         (t/is (= (:id lib-edit) (peek (get-in @store [:persistence :queue]))))
         (t/is (= [:update-file-v2] (mapv first (calls))))
         (t/is (empty? @acks)))))))

(t/deftest ^:async a-library-post-not-found-does-not-resolve-an-earlier-uncertain-attempt
  (let [backoff (rx/subject)]
    (await
     (mock/with-mocks*
       {rx/timer (mock/stub (fn [ms] (if (= 2000 ms) backoff (rx/subject))))
        i18n/tr tr-stub}
       (await
        (with-library-save-race
          true
          (^:async fn [{:keys [store calls read-answer lib-answer] :as fixture}]
            (rx/push! read-answer (ex-info "Library read unavailable" {:type :not-found}))
            (await (async/settle))
            (rx/push! lib-answer (ex-info "Response lost" {:type :network}))
            (await (async/settle))
            (t/is (= :retrying (get-in @store [:persistence :status])))
            (t/is (= [:get-file :update-file-v2] (mapv first (calls))))
            (rx/push! backoff :tick)
            (await (async/settle))
            (let [[_ [_ first-attempt] [_ retry-attempt]] (calls)]
              (t/is (= [:get-file :update-file-v2 :update-file-v2] (mapv first (calls))))
              (t/is (= (:commits first-attempt) (:commits retry-attempt))))
            (rx/push! lib-answer (ex-info "Library save unavailable" {:type :not-found}))
            (await (async/settle))
            (await (expect-rejection-to-release-consumer fixture 2))
            (t/is (= (tr-stub "errors.save-library-unavailable-after-uncertain-attempt" "Shared library")
                     (get-in @store [:notification :content]))))))))))

(t/deftest ^:async a-library-restore-coalesces-the-team-notices-and-reads-only-the-library
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store file-id team-id page-id shape-id response requests]}]
       (let [library-id (uuid/next)
             color-id   (uuid/next)
             library    {:id library-id :vern 22 :revn 5 :synced-at (ct/now) :is-indirect true
                         :data {:colors {color-id (library-color color-id "Original library")}}}
             msg        (library-invalidation team-id library-id 11 7)
             later      (library-change-msg {:topic team-id :file-id library-id :vern 4 :revn 8
                                             :changes [{:type :mod-color :color (library-color color-id "Delta only")}]})
             pending    {:file-id file-id :file-vern 0
                         :redo-changes [(thp/rename page-id shape-id "Pending consumer edit")]}
             load-id    (:workspace-load-id @store)
             effects    (atom [])
             sub        (->> (ptk/input-stream store)
                             (rx/filter library-effect?)
                             (rx/subs! #(swap! effects conj (ptk/type %))))]
         (try
           (ptk/emit! store #(-> %
                                 (put-linked-library library)
                                 (assoc-in [:persistence :buffer] [pending])
                                 (assoc-in [:files file-id :data :pages-index page-id :objects shape-id :name]
                                           "Pending consumer edit"))
                      (websocket-message msg)
                      (websocket-message msg)
                      (websocket-message later))
           (await (async/settle))
           (t/is (= [library-id] (get-file-reads requests)))
           (t/is (= "no-store" (::rp/cache (meta (get-in @requests [0 1])))))
           (t/is (= "Original library" (get-color-name store library-id color-id)))
           (t/is (empty? @effects))
           (rx/push! response (assoc library :vern 11 :revn 7))
           (await (async/settle))
           (t/is (= 5 (get-in @store [:files library-id :revn])) "the second notice raises the minimum")
           (t/is (= [library-id library-id] (get-file-reads requests)))
           (t/is (= "no-store" (::rp/cache (meta (get-in @requests [1 1])))))
           (rx/push! response (-> library
                                  (dissoc :synced-at :is-indirect)
                                  (assoc :vern 4 :revn 8)
                                  (assoc-in [:data :colors color-id :name] "Fresh library")))
           (await (async/settle))
           (ptk/emit! store (websocket-message msg) (websocket-message later))
           (await (async/settle))
           (t/is (= [file-id load-id page-id] ((juxt :current-file-id :workspace-load-id :current-page-id) @store)))
           (t/is (= "Pending consumer edit" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= [pending] (get-in @store [:persistence :buffer])))
           (t/is (= {:library-of file-id :synced-at (:synced-at library) :is-indirect true :vern 4 :revn 8}
                    (select-keys (get-in @store [:files library-id]) [:library-of :synced-at :is-indirect :vern :revn])))
           (t/is (= "Fresh library" (get-color-name store library-id color-id)))
           (t/is (= [::dwl/notify-sync-file] @effects))
           (t/is (nil? (::modal/modal @store)))
           (t/is (= [library-id library-id] (get-file-reads requests)))
           (finally (rx/dispose! sub))))))))

(t/deftest ^:async a-cross-version-team-delta-must-be-newer-than-the-latest-filtered-revision
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store file-id team-id response requests]}]
       (let [library-id (uuid/next)
             color-id   (uuid/next)
             library    {:id library-id :vern 9 :revn 5 :data {:colors {color-id (library-color color-id "Original")}}}
             delta      (library-change-msg {:file-id library-id :topic team-id :vern 9 :revn 8
                                             :changes [{:type :mod-color :color (library-color color-id "Recent")}]})]
         (ptk/emit! store #(put-linked-library % library) (websocket-message delta))
         (await (async/settle))
         (t/is (= "Recent" (get-color-name store library-id color-id)))
         (ptk/emit! store (websocket-message (library-invalidation team-id library-id 0 7))
                    (websocket-message (assoc delta :vern 0)))
         (await (async/settle))
         (t/is (empty? (get-file-reads requests)) "the missing team revision is not a newer base")
         (ptk/emit! store (websocket-message (assoc delta :vern 0 :revn 9)))
         (await (async/settle))
         (t/is (= [library-id] (get-file-reads requests)) "a newer delta from another version requests a base")
         (t/is (= "Recent" (get-color-name store library-id color-id))
               "the delta from a different version cannot apply")
         (rx/push! response (-> library (assoc :vern 0 :revn 9)
                                (assoc-in [:data :colors color-id :name] "New base")))
         (await (async/settle))
         (t/is (= "New base" (get-color-name store library-id color-id)))
         (t/is (= 9 (get-in @store [:persistence :file-order library-id :through])))
         (t/is (= file-id (:current-file-id @store))))))))

(t/deftest ^:async a-library-restore-read-cannot-install-after-the-consumer-reopens
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store team-id response requests]}]
       (let [library {:id (uuid/next) :vern 0 :revn 5 :data {}}
             id      (:id library)
             msg     (library-invalidation team-id id 19 6)]
         (ptk/emit! store #(put-linked-library % library) (websocket-message msg))
         (await (async/settle))
         (t/is (= [id] (get-file-reads requests)))
         (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
         (rx/push! response (assoc library :vern 19 :revn 6))
         (await (async/settle))
         (t/is (= 0 (get-in @store [:files id :vern])))
         (t/is (nil? (::modal/modal @store))))))))

(t/deftest ^:async retrying-a-restore-read-after-unlinking-does-not-request-the-library
  (await
   (with-reconnect-subscription
     {:flags #{}}
     (^:async fn [{:keys [store team-id response requests]}]
       (let [library {:id (uuid/next) :vern 0 :revn 5 :data {}}
             id      (:id library)]
         (ptk/emit! store #(put-linked-library % library)
                    (websocket-message (library-invalidation team-id id 19 6)))
         (await (async/settle))
         (t/is (= [id] (get-file-reads requests)))
         (rx/push! response nil)
         (await (async/settle))
         (ptk/emit! store #(update % :files dissoc id))
         (await (retry-reconciliation store))
         (t/is (nil? (get-in @store [:files id])))
         (t/is (nil? (get-in @store [:persistence :reconciliations id])))
         (t/is (nil? (:notification @store)))
         (t/is (= [id] (get-file-reads requests))))))))

(t/deftest ^:async a-library-restore-waits-for-the-post-and-never-replays-its-confirmed-edit
  (let [post (rx/subject)
        read (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{}
        dws/send (mock/stub (fn [_] (ptk/data-event ::sent {})))}
       (await
        (thp/with-persistence
          (^:async fn [{:keys [store file-id requests requests$]}]
            (let [library-id (uuid/next)
                  team-id    (uuid/next)
                  load-id    (uuid/next)
                  page-id    (uuid/next)
                  shape-id   (uuid/next)
                  library    {:id library-id :vern 0 :revn 5
                              :data (thp/file-data page-id shape-id "Original")}
                  edit       (dch/commit {:file-id library-id :file-vern 0 :file-revn 5
                                          :redo-changes [(thp/rename page-id shape-id "Sent")]
                                          :undo-changes [(thp/rename page-id shape-id "Original")]})
                  calls      #(filterv (comp #{:update-file-v2 :get-file} first) @requests)]
              (ptk/emit! store #(-> %
                                    (assoc :workspace-load-id load-id)
                                    (put-linked-library library))
                         (dwntf/initialize team-id file-id) edit ::dps/force-persist)
              (await (async/wait-for #(seq (calls)) "the POST starts" {:signal requests$}))
              (ptk/emit! store (websocket-message (library-invalidation team-id library-id 19 7)))
              (await (async/settle))
              (t/is (= [:update-file-v2] (mapv first (calls))))
              (t/is (= "Sent" (thp/shape-name store library-id page-id shape-id)))
              (t/is (= [(:id @edit)] (vec (get-in @store [:persistence :queue]))))
              (rx/push! post (thp/save-response 5))
              (await (async/settle))
              (t/is (= [:update-file-v2 :get-file] (mapv first (calls)))
                    "the restore demand survives the acknowledgement of an otherwise ordinary POST")
              (t/is (true? (get-in @store [:persistence :index (:id @edit) :confirmed])))
              (ptk/emit! store (websocket-message (library-invalidation team-id library-id 20 8)))
              (await (async/settle))
              (rx/push! read {:id library-id :vern 19 :revn 7
                              :data (thp/file-data page-id shape-id "First restored library")})
              (await (async/settle))
              (t/is (= "Sent" (thp/shape-name store library-id page-id shape-id))
                    "a read behind the highest notice cannot settle the confirmed edit")
              (t/is (= [(:id @edit)] (vec (get-in @store [:persistence :queue]))))
              (await (retry-reconciliation store))
              (t/is (= [:update-file-v2 :get-file :get-file] (mapv first (calls))))
              (rx/push! read {:id library-id :vern 20 :revn 8
                              :data (thp/file-data page-id shape-id "Restored")})
              (await (async/settle))
              (t/is (= "Restored" (thp/shape-name store library-id page-id shape-id)))
              (t/is (= file-id (:current-file-id @store)))
              (t/is (empty? (get-in @store [:persistence :queue])))
              (t/is (nil? (::modal/modal @store)))
              (t/is (= [[:update-file-v2 library-id nil]
                        [:get-file library-id "no-store"]
                        [:get-file library-id "no-store"]]
                       (mapv (fn [[cmd params]] [cmd (:id params) (::rp/cache (meta params))])
                             (calls))))))
          (fn [cmd _]
            (->> (case cmd :update-file-v2 post :get-file read (rx/empty))
                 (rx/take 1)
                 (rx/observe-on :async)))))))))

(t/deftest ^:async an-unmarked-delta-does-not-run-effects-just-because-the-open-file-is-shared
  (let [set-id (uuid/next)
        events (await (watch-file-change
                       (file-change-msg {:changes [{:type :set-token-set :id set-id
                                                    :attrs {:id set-id :name "Peer set"}}]})))]
    (t/is (= ::dch/rebase-commits (ptk/type (first events))))
    (t/is (some (ptk/type? ::dps/record-remote-changes) events))
    (t/is (not-any? library-effect? events))))

(t/deftest a-file-delta-rejects-a-non-boolean-library-flag
  (t/is (thrown? js/Error
                 (dwntf/handle-file-change (file-change-msg {:library-change "true"})))))

(defn- ^:async stale-share-file-delivery
  [first-topic]
  (let [save (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [team-id     (uuid/next)
               page-id     (uuid/next)
               shape-id    (uuid/next)
               set-id      (uuid/next)
               local       (dch/commit {:file-id file-id :file-revn 0 :file-vern 0 :features #{}
                                        :redo-changes [(thp/rename page-id shape-id "Local edit")]
                                        :undo-changes [(thp/rename page-id shape-id "Original")]})
               token-edit  {:type :set-token-set :id set-id :attrs {:id set-id :name "Peer set"}}
               page-edit   {:type :mod-page :id page-id :name "Peer page"}
               common      {:file-id file-id :profile-id (uuid/next) :session-id (uuid/next)
                            :revn 1 :vern 0}
               ;; Only the file topic has the complete changes and row ID.
               file-msg    (assoc common :type :file-change :topic file-id :library-change true
                                  :changes [page-edit token-edit] :revision-ids [(uuid/next)])
               team-msg    (assoc common :type :library-change :topic team-id
                                  :modified-at (ct/now) :changes [token-edit])
               [first-msg second-msg] (if (= first-topic :file)
                                        [file-msg team-msg]
                                        [team-msg file-msg])
               effects     (atom [])
               seen        (->> (ptk/input-stream store)
                                (rx/filter library-effect?)
                                (rx/subs!
                                 (fn [event]
                                   (let [data (get-in @store [:files file-id :data])]
                                     (swap! effects conj [(ptk/type event)
                                                          (get-in data [:pages-index page-id :name])
                                                          (ctob/get-name (ctob/get-set (:tokens-lib data) set-id))])))))]
           (try
             (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Original"))
                        #(-> %
                             (assoc-in [:files file-id :is-shared] false)
                             (assoc-in [:persistence :file-order file-id] (porder/loaded 0 0)))
                        (dwntf/initialize team-id file-id)
                        local)
             (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                          "the local edit is pending"))
             (ptk/emit! store (websocket-message first-msg))
             (if (= first-topic :team)
               (do
                 (await (async/settle))
                 (t/is (= "Page" (get-in @store [:files file-id :data :pages-index page-id :name])))
                 (t/is (empty? @effects) "the team copy cannot run effects on its own"))
               (await (async/wait-for-store store #(= 1 (get-in @store [:files file-id :revn]))
                                            "the full delta applies before the team copy arrives")))
             (ptk/emit! store (websocket-message second-msg))
             (await (async/wait-for-store store #(>= (count @effects) 3)
                                          "the installed file delta emits its library effects"))
             (ptk/emit! store (websocket-message file-msg)
                        (websocket-message (assoc file-msg :vern 1 :repaired true)))
             (await (async/settle))
             (t/is (= {::dwl/library-change-effects 1 ::dwl/notify-sync-file 1
                       ::dwtp/propagate-workspace-tokens 1}
                      (frequencies (map first @effects))))
             (t/is (every? #(= ["Peer page" "Peer set"] (subvec % 1)) @effects)
                   "effects only see complete, updated file data")
             (t/is (= 1 (count (get-in @store [:persistence :remote-changes file-id])))
                   "only the full delta is applied under the pending local edit")
             (t/is (= "Local edit" (thp/shape-name store file-id page-id shape-id)))
             (t/is (false? (get-in @store [:files file-id :is-shared]))
                   "the flag does not change the opening's share status")
             (t/is (empty? (get-file-reads requests)))

             (ptk/emit! store ::dps/force-persist)
             (await (async/wait-for #(some (fn [[cmd _]] (= cmd :update-file-v2)) @requests)
                                    "the save queue sends the pending local edit" {:signal requests$}))
             (let [[[_ params] :as saves] (filter #(= :update-file-v2 (first %)) @requests)]
               (t/is (= 1 (count saves)))
               (t/is (= 1 (:revn params))))
             (rx/push! save (thp/save-response 1))
             (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                          "the local save settles without a reconciliation"))
             (t/is (empty? (get-file-reads requests)))
             (finally (rx/dispose! seen)))))
       (fn [command _]
         (->> (case command
                :update-file-v2 save
                :get-file-object-thumbnails (rx/of {})
                (rx/empty))
              (rx/observe-on :async)))))))

(t/deftest ^:async a-stale-private-tab-ignores-the-team-copy-before-the-marked-file-delta
  (await (stale-share-file-delivery :team)))

(t/deftest ^:async a-stale-private-tab-ignores-the-team-copy-after-the-marked-file-delta
  (await (stale-share-file-delivery :file)))

(t/deftest ^:async a-shared-open-file-applies-the-aggregate-only-from-the-file-topic
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id store requests]}]
       (let [page-id       (uuid/next)
             shape-id      (uuid/next)
             color-id      (uuid/next)
             set-id        (uuid/next)
             original      (assoc-in (thp/file-data page-id shape-id "Original")
                                     [:colors color-id] (library-color color-id "Original color"))
             local         (dch/commit {:file-id file-id :file-revn 0 :file-vern 0
                                        :redo-changes [(thp/rename page-id shape-id "Local edit")]
                                        :undo-changes [(thp/rename page-id shape-id "Original")]})
             team-changes  [{:type :mod-color :color (library-color color-id "Peer color")}
                            {:type :set-token-set :id set-id :attrs {:id set-id :name "Peer set"}}
                            (thp/rename page-id shape-id "Repaired")
                            (thp/set-attr page-id shape-id :opacity 0.7)]
             library-msg   (library-change-msg {:file-id file-id :revn 2 :repair-base-revn 0
                                                :repaired true
                                                :changes team-changes})
             file-msg      (-> library-msg
                               (assoc :type :file-change :library-change true
                                      :revision-ids [(uuid/next) (uuid/next)])
                               (dissoc :modified-at)
                               (assoc :changes (into [{:type :mod-page :id page-id :name "Peer page"}]
                                                     team-changes)))]
         (ptk/emit! store (thp/open-file file-id page-id original)
                    #(assoc-in % [:files file-id :is-shared] true)
                    local)
         (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                      "the local edit is pending"))

         ;; The library delivery comes first but has only the filtered delta.
         (ptk/emit! store (dwntf/handle-library-change library-msg))
         (await (async/settle))
         (t/is (= "Original color" (get-color-name store file-id color-id)))

         (ptk/emit! store (dwntf/handle-file-change file-msg))
         (await (async/wait-for-store store #(= 2 (get-in @store [:files file-id :revn]))
                                      "the full aggregate is installed"))
         (ptk/emit! store (dwntf/handle-library-change library-msg))
         (await (async/settle))
         (t/is (= "Peer page" (get-in @store [:files file-id :data :pages-index page-id :name])))
         (t/is (= "Peer color" (get-color-name store file-id color-id)))
         (t/is (= 0.7 (thp/shape-attr store file-id page-id shape-id :opacity)))
         (t/is (= "Local edit" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= 1 (count (get-in @store [:persistence :remote-changes file-id])))
               "only one remote batch is retained under the pending edit")
         (t/is (= dps/file-repaired-tag (get-in @store [:notification :tag]))
               "the repair notice takes priority over the token-set update notice")
         (t/is (empty? (get-file-reads requests))))))))

(defn- library-data
  [file-id color]
  {:id file-id :pages [] :pages-index {} :colors {(:id color) color}})

(defn- load-linked-library
  [file-id library-id color synced-at & [vern]]
  (let [library {:id library-id :library-of file-id :synced-at synced-at
                 :revn 6 :vern (or vern 0) :data (library-data library-id color)}]
    (fn [state]
      (-> state
          (assoc :workspace-load-id (uuid/next))
          (assoc-in [:files file-id :data] {:id file-id :pages [] :pages-index {}})
          (assoc-in [:files library-id] library)
          (dps/file-base-loaded library)))))

(defn- read-file-response
  [read]
  (fn [command _]
    (->> (case command
           :get-file read
           :get-file-object-thumbnails (rx/of {})
           (rx/empty))
         (rx/observe-on :async))))

(defn- height-set
  [name value]
  (ctob/make-token-set
   :name name
   :tokens {"size" (ctob/make-token :name "size" :type :sizing :value value)}))

(defn- token-status
  [sets]
  (ctos/make-tokens-status :active-set-ids (into #{} (map ctob/get-id) sets)))

(defn- ^:async marked-file-reconciliation
  [mark-first?]
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page-id (uuid/next)
               set-id  (uuid/next)
               data    (assoc (thp/file-data page-id (uuid/next) "Original") :id file-id)
               msg     (file-change-msg {:file-id file-id :revn 2 :revision-ids [(uuid/next)]
                                         :changes [{:type :set-token-set :id set-id
                                                    :attrs {:id set-id :name "Delta set"}}]})
               read-set (height-set "Read set" "16")
               tokens  (ctob/add-set (ctob/make-tokens-lib) read-set)
               effects (atom [])
               sub     (->> (ptk/input-stream store)
                            (rx/filter library-effect?)
                            (rx/subs! (fn [event]
                                        (swap! effects conj
                                               [(ptk/type event)
                                                (get-in @store [:files file-id :data :tokens-lib])]))))]
           (try
             (ptk/emit! store (thp/open-file file-id page-id data)
                        #(-> %
                             (assoc-in [:files file-id :is-shared] false)
                             (assoc-in [:persistence :file-order file-id] (porder/loaded 0 0)))
                        (dwntf/handle-file-change (cond-> msg mark-first? (assoc :library-change true))))
             (await (async/wait-for #(seq (get-file-reads requests))
                                    "the full delta has a gap and requires a read" {:signal requests$}))
             (ptk/emit! store
                        (dwntf/handle-file-change
                         (cond-> (assoc msg :revn 3 :revision-ids [(uuid/next)])
                           (not mark-first?) (assoc :library-change true)))
                        (dwntf/handle-file-change
                         (assoc msg :revn 4 :revision-ids [(uuid/next)] :changes [])))
             (await (async/settle))
             (t/is (empty? @effects) "the skipped delta emits no library effects")
             (rx/push! read {:id file-id :revn 4 :vern 0 :is-shared false
                             :data (assoc data :tokens-lib tokens :tokens-status (token-status [read-set]))})
             (await (async/wait-for-store store #(>= (count @effects) 2)
                                          "the installed base emits its effects"))
             (await (async/settle))
             (t/is (= #{[::dwl/notify-sync-file tokens] [::dwtp/propagate-workspace-tokens tokens]}
                      (set @effects)))
             (t/is (= 2 (count @effects)) "the authoritative data only runs each effect once")
             (t/is (= [file-id] (get-file-reads requests)))
             (t/is (nil? (:notification @store)) "a read cannot identify which token sets or themes changed")
             (finally (rx/dispose! sub)))))
       (read-file-response read)))))

(t/deftest ^:async a-marked-delta-reconciles-the-open-file-despite-stale-share-status
  (await (marked-file-reconciliation true)))

(t/deftest ^:async a-marked-delta-joins-an-in-flight-read-without-discarding-its-effects
  (await (marked-file-reconciliation false)))

(defn- ^:async with-preview-reconciliation
  [scenario & {:keys [tokens-source before-preview]}]
  (let [history (rx/subject)
        delta   (rx/subject)
        read    (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$] :as fixture}]
         (let [team-id     (uuid/next)
               page-id     (uuid/next)
               shape-id    (uuid/next)
               snapshot-id (uuid/next)
               live-set    (height-set "Live set" "24")
               ref-set     (height-set "Reference set" "8")
               ref-id      (ctob/get-id ref-set)
               base-tokens (reduce ctob/add-set (ctob/make-tokens-lib) [live-set ref-set])
               token-id    (:id (ctob/get-token-by-name base-tokens "Reference set" "size"))
               peer-tokens (ctob/update-token base-tokens ref-id token-id #(assoc % :value "16"))
               status      (token-status [live-set ref-set])
               data        (cond-> (assoc (thp/file-data page-id shape-id "Live")
                                          :id file-id :tokens-lib base-tokens :tokens-status status)
                             tokens-source (assoc :tokens-source tokens-source))
               historical  (assoc (thp/file-data page-id shape-id "Historical") :id file-id)
               effects     (atom [])
               sub         (->> (ptk/input-stream store)
                                (rx/filter library-effect?)
                                (rx/subs!
                                 (fn [event]
                                   (let [file (get-in @store [:files file-id])]
                                     (swap! effects conj
                                            [(ptk/type event)
                                             (:revn file)
                                             (datafy (get-in file [:data :tokens-lib]))
                                             (thp/shape-name store file-id page-id shape-id)])))))]
           (try
             (let [fixture (assoc fixture
                                  :read read :delta delta :data data :page-id page-id :shape-id shape-id
                                  :base-tokens base-tokens :peer-tokens peer-tokens :effects effects
                                  :ref-id ref-id :token-id token-id :live-set live-set)]
               (ptk/emit! store (thp/open-file file-id page-id data)
                          #(-> %
                               (assoc :workspace-load-id (uuid/next))
                               (update-in [:files file-id] assoc :vern 0 :is-shared false))
                          (dwntf/initialize team-id file-id))
               (when before-preview (await (before-preview fixture)))
               (ptk/emit! store (dwv/enter-preview snapshot-id))
               (await (async/wait-for #(some (comp #{:get-file-snapshot} first) @requests)
                                      "the historical version is requested" {:signal requests$}))
               (rx/push! history {:id file-id :vern 0 :revn 0 :data historical})
               (await (async/wait-for-store store #(= "Historical" (thp/shape-name store file-id page-id shape-id))
                                            "the historical version is visible"))
               (await (scenario fixture)))
             (finally (rx/dispose! sub)))))
       (fn [command _]
         (->> (case command
                :get-file-snapshot history
                :get-file-changes delta
                :get-file read
                (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(defn- ^:async request-preview-file
  [{:keys [file-id store requests requests$]} revn library-change]
  (let [expected (conj (get-file-reads requests) file-id)
        message  (file-change-msg (cond-> {:file-id file-id :topic file-id :revn revn
                                           :revision-ids [(uuid/next)]}
                                    library-change (assoc :library-change true)))]
    (ptk/emit! store (websocket-message message))
    (await (async/wait-for #(= expected (get-file-reads requests))
                           "the WebSocket delta requires a fresh live file" {:signal requests$}))))

(defn- ^:async reconcile-preview-file
  [{:keys [file-id store read data] :as fixture} revn library-change tokens
   & {:keys [shared tokens-status] :or {shared false}}]
  (await (request-preview-file fixture revn library-change))
  (rx/push! read {:id file-id :vern 0 :revn revn :is-shared shared
                  :data (cond-> (assoc data :tokens-lib tokens)
                          tokens-status (assoc :tokens-status tokens-status))})
  (await (async/wait-for-store store #(= revn (get-in @store [:workspace-versions :backup :revn]))
                               "the result is installed in the live backup")))

(defn- ^:async leave-preview
  [store]
  (ptk/emit! store (dwv/exit-preview))
  (await (async/wait-for-store store #(nil? (get-in @store [:workspace-global :preview-id]))
                               "the preview ends"))
  (await (async/settle)))

(t/deftest ^:async entering-preview-keeps-the-in-flight-library-range-but-defers-its-effects
  (let [library-id (uuid/next)]
    (await
     (mock/with-mocks*
       {cf/flags #{:file-catch-up}}
       (await
        (with-preview-reconciliation
          (^:async fn [{:keys [store delta file-id page-id shape-id peer-tokens effects requests]}]
            (rx/push! delta {:head 2 :through 2 :vern 0 :head-modified-at (ct/inst 2000)
                             :rows [{:id (uuid/next) :revn 2 :origin :system
                                     :changes [{:type :patch-data :set {:tokens-lib peer-tokens}}]}]})
            (await (async/wait-for-store store #(= 2 (get-in @store [:files library-id :revn]))
                                         "the in-flight range installs while previewing the consumer"))
            (t/is (= "Historical" (thp/shape-name store file-id page-id shape-id)))
            (t/is (empty? @effects))
            (await (leave-preview store))
            (t/is (= {::dwtp/propagate-workspace-tokens 1 ::dwl/notify-sync-file 1 ::dwl/library-change-effects 1}
                     (frequencies (map first @effects))))
            (t/is (every? #(= "Live" (peek %)) @effects))
            (t/is (empty? (get-file-reads requests))))
          :tokens-source library-id
          :before-preview
          (^:async fn [{:keys [store file-id base-tokens requests requests$]}]
            (let [load-id (:workspace-load-id @store)
                  link-id [load-id (uuid/next)]
                  scope   {:library-consumer file-id :load-id load-id :library-link-id link-id}
                  library (with-meta {:id library-id :revn 1 :vern 0
                                      :data {:id library-id :pages [] :pages-index {} :tokens-lib base-tokens}}
                            {::dps/fresh-file-read true ::dps/direct-file-read true})]
              (ptk/emit! store
                         (dwl/libraries-fetched file-id load-id [{:id library-id :library-link-id link-id}])
                         (dps/linked-library-loaded scope library)
                         (dps/request-catch-up library-id load-id {:minimum 2 :notice-vern 0 :library-notice true}))
              (await (async/wait-for #(some (comp #{:get-file-changes} first) @requests)
                                     "request the library range before preview" {:signal requests$}))))))))))

(t/deftest ^:async a-library-restore-defers-token-effects-during-preview
  (let [library-id (uuid/next)]
    (await
     (with-preview-reconciliation
       (^:async fn [{:keys [file-id store read requests requests$ page-id shape-id base-tokens peer-tokens effects]}]
         (let [team-id (uuid/next)
               library {:id library-id :library-of file-id :revn 1 :vern 0
                        :data {:id library-id :pages [] :pages-index {} :tokens-lib base-tokens}}]
           (ptk/emit! store
                      #(-> %
                           (assoc :current-team-id team-id)
                           (assoc-in [:files library-id] library))
                      (dwntf/handle-library-restored
                       {:topic team-id :file-id library-id :revn 2 :vern 1}))
           (await (async/wait-for #(= [library-id] (get-file-reads requests))
                                  "the restore reads the linked library" {:signal requests$}))
           (rx/push! read (-> library
                              (assoc :revn 2 :vern 1)
                              (assoc-in [:data :tokens-lib] peer-tokens)))
           (await (async/wait-for-store store #(= 1 (get-in @store [:files library-id :vern]))
                                        "the restored library installs during preview"))
           (t/is (= "Historical" (thp/shape-name store file-id page-id shape-id)))
           (t/is (empty? @effects))
           (await (leave-preview store))
           (t/is (= [::dwl/notify-sync-file ::dwtp/propagate-workspace-tokens]
                    (mapv first @effects)))
           (t/is (every? #(= "Live" (peek %)) @effects))))
       :tokens-source library-id))))

(t/deftest ^:async preview-defers-marked-library-effects-until-the-last-live-file-is-visible
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [file-id store page-id shape-id peer-tokens effects] :as fixture}]
       (await (reconcile-preview-file fixture 2 true peer-tokens))
       ;; An unmarked later read must not lose the first read's effects.
       (await (reconcile-preview-file fixture 3 false (ctob/make-tokens-lib (datafy peer-tokens))))
       (await (async/settle))
       (t/is (= "Historical" (thp/shape-name store file-id page-id shape-id)))
       (t/is (nil? (get-in @store [:files file-id :data :tokens-lib])))
       (t/is (empty? @effects) "no library effects run against the snapshot")
       (await (leave-preview store))
       (let [live [3 (datafy peer-tokens) "Live"]]
         (t/is (= #{(into [::dwl/notify-sync-file] live)
                    (into [::dwtp/propagate-workspace-tokens] live)}
                  (set @effects)))
         (t/is (= 2 (count @effects)) "each effect runs once on the latest live data"))))))

(t/deftest ^:async preview-does-not-propagate-tokens-that-return-to-their-original-values
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [store base-tokens peer-tokens ref-id token-id effects] :as fixture}]
       (await (reconcile-preview-file fixture 2 true peer-tokens))
       (let [restored (with-redefs [ct/now (constantly (ct/inst 0))]
                        (ctob/update-token peer-tokens ref-id token-id #(assoc % :value "8")))]
         (t/is (= "8" (:value (ctob/get-token restored ref-id token-id))))
         (t/is (not= (:modified-at (ctob/get-token base-tokens ref-id token-id))
                     (:modified-at (ctob/get-token restored ref-id token-id))))
         (t/is (not= (ctob/get-modified-at (ctob/get-set base-tokens ref-id))
                     (ctob/get-modified-at (ctob/get-set restored ref-id))))
         (await (reconcile-preview-file fixture 3 true restored))
         (await (leave-preview store))
         (t/is (= [[::dwl/notify-sync-file 3 (datafy restored) "Live"]] @effects)))))))

(t/deftest ^:async preview-propagates-after-a-read-that-only-reorders-token-sets
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [file-id store data base-tokens effects] :as fixture}]
       (let [reordered (reduce ctob/add-set
                               (ctob/make-tokens-lib (dissoc (datafy base-tokens) :sets))
                               (reverse (ctob/get-sets base-tokens)))
             status    (:tokens-status data)]
         (t/is (= (datafy base-tokens) (datafy reordered)) "the set contents have not changed")
         (t/is (= "8" (get-in (cfo/get-tokens-in-active-sets status base-tokens) ["size" :value])))
         (t/is (= "24" (get-in (cfo/get-tokens-in-active-sets status reordered) ["size" :value])))
         (t/is (= ["Live set" "Reference set"] (ctob/get-set-names base-tokens)))
         (await (reconcile-preview-file fixture 2 true reordered))
         (await (leave-preview store))
         (t/is (= ["Reference set" "Live set"]
                  (ctob/get-set-names (get-in @store [:files file-id :data :tokens-lib]))))
         (t/is (= [[::dwtp/propagate-workspace-tokens 2 (datafy reordered) "Live"]]
                  (filterv #(= ::dwtp/propagate-workspace-tokens (first %)) @effects))))))))

(t/deftest ^:async preview-propagates-after-a-read-that-only-changes-active-sets
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [file-id store base-tokens live-set effects] :as fixture}]
       (let [status (token-status [live-set])]
         (await (reconcile-preview-file fixture 2 true base-tokens :tokens-status status))
         (await (leave-preview store))
         (t/is (= "24" (get-in (cfo/get-tokens-in-active-sets
                                (get-in @store [:files file-id :data :tokens-status]) base-tokens)
                               ["size" :value])))
         (t/is (= [::dwl/notify-sync-file ::dwtp/propagate-workspace-tokens]
                  (mapv first @effects))))))))

(t/deftest ^:async preview-notifies-without-propagating-after-library-metadata-changes
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [store base-tokens ref-id effects] :as fixture}]
       (let [updated (-> base-tokens
                         (ctob/update-set ref-id #(ctob/set-description % "Reference sizes"))
                         (ctob/update-theme ctob/hidden-theme-id #(assoc % :description "Active sets")))]
         (t/is (not= (datafy base-tokens) (datafy updated)))
         (await (reconcile-preview-file fixture 2 true updated))
         (await (leave-preview store))
         (t/is (= [[::dwl/notify-sync-file 2 (datafy updated) "Live"]] @effects)))))))

(t/deftest ^:async preview-notifies-without-propagating-after-an-inactive-set-is-added
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [store base-tokens effects] :as fixture}]
       (let [updated (ctob/add-set base-tokens (height-set "Inactive set" "32"))]
         (await (reconcile-preview-file fixture 2 true updated))
         (await (leave-preview store))
         (t/is (= [[::dwl/notify-sync-file 2 (datafy updated) "Live"]] @effects)))))))

(t/deftest ^:async preview-propagates-after-a-read-that-changes-a-token-reference
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [store base-tokens ref-id token-id effects] :as fixture}]
       (let [updated (ctob/update-token base-tokens ref-id token-id #(assoc % :value "{other-size}"))]
         (await (reconcile-preview-file fixture 2 true updated))
         (await (leave-preview store))
         (t/is (= [::dwl/notify-sync-file ::dwtp/propagate-workspace-tokens]
                  (mapv first @effects))))))))

(t/deftest ^:async preview-uses-the-share-status-of-the-reconciled-file
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [store peer-tokens effects] :as fixture}]
       (await (reconcile-preview-file fixture 2 false peer-tokens :shared true))
       (await (leave-preview store))
       (t/is (= [[::dwl/notify-sync-file 2 (datafy peer-tokens) "Live"]
                 [::dwtp/propagate-workspace-tokens 2 (datafy peer-tokens) "Live"]]
                @effects))))))

(t/deftest ^:async preview-does-not-propagate-tokens-from-an-inactive-source
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [store peer-tokens effects] :as fixture}]
       (await (reconcile-preview-file fixture 2 true peer-tokens))
       (await (leave-preview store))
       (t/is (= [[::dwl/notify-sync-file 2 (datafy peer-tokens) "Live"]] @effects)))
     :tokens-source (uuid/next))))

(t/deftest ^:async preview-library-effects-do-not-cross-workspace-openings
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [store peer-tokens effects] :as fixture}]
       (await (reconcile-preview-file fixture 2 true peer-tokens))
       (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
       (await (leave-preview store))
       (t/is (empty? @effects))))))

(t/deftest ^:async preview-library-effects-do-not-cross-file-versions
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [file-id store peer-tokens effects] :as fixture}]
       (await (reconcile-preview-file fixture 2 true peer-tokens))
       ;; Simulate a restored live version without also changing the opening,
       ;; to isolate the version guard at delivery.
       (ptk/emit! store #(assoc-in % [:workspace-versions :backup :vern] 1))
       (await (leave-preview store))
       (t/is (= 1 (get-in @store [:files file-id :vern])))
       (t/is (empty? @effects))))))

(t/deftest ^:async exiting-preview-before-the-read-uses-normal-reconciliation
  (await
   (with-preview-reconciliation
     (^:async fn [{:keys [file-id store read data peer-tokens effects] :as fixture}]
       (await (request-preview-file fixture 2 true))
       (await (leave-preview store))
       (t/is (empty? @effects) "leaving the preview does not run effects for an in-flight read")
       (rx/push! read {:id file-id :vern 0 :revn 2 :is-shared false :data (assoc data :tokens-lib peer-tokens)})
       (await (async/wait-for-store store #(= 2 (get-in @store [:files file-id :revn]))
                                    "the read is installed in the live file"))
       (await (async/settle))
       (t/is (= [[::dwl/notify-sync-file 2 (datafy peer-tokens) "Live"]
                 [::dwtp/propagate-workspace-tokens 2 (datafy peer-tokens) "Live"]]
                @effects))))))

(t/deftest ^:async an-in-flight-read-ignores-marked-duplicates-and-other-versions
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page-id   (uuid/next)
               data      (assoc (thp/file-data page-id (uuid/next) "Original") :id file-id)
               msg       (file-change-msg {:file-id file-id :vern 1 :revision-ids [(uuid/next)]
                                           :library-change true
                                           :changes [{:type :add-color
                                                      :color (library-color (uuid/next) "Peer color")}]})
               gap       (-> msg
                             (dissoc :library-change)
                             (assoc :revn 3 :changes [] :revision-ids [(uuid/next)]))
               stale     (assoc msg :vern 0 :repaired true :revision-ids [(uuid/next)])
               tokens    (-> (ctob/make-tokens-lib)
                             (ctob/add-set (ctob/make-token-set {:id (uuid/next) :name "Read set"})))
               effects   (atom [])
               sub       (->> (ptk/input-stream store)
                              (rx/filter library-effect?)
                              (rx/subs! #(swap! effects conj (ptk/type %))))]
           (try
             (ptk/emit! store (thp/open-file file-id page-id data)
                        #(-> %
                             (update-in [:files file-id] assoc :vern 1 :is-shared true)
                             (assoc-in [:persistence :file-order file-id] (porder/loaded 1 0)))
                        (dwntf/handle-file-change msg))
             (await (async/wait-for-store store #(= 2 (count @effects))
                                          "the marked delta applies once"))
             (ptk/emit! store (dwntf/handle-file-change gap))
             (await (async/wait-for #(seq (get-file-reads requests))
                                    "the unmarked delta requires a read" {:signal requests$}))
             (ptk/emit! store (dwntf/handle-file-change msg) (dwntf/handle-file-change stale))
             (await (async/settle))
             (rx/push! read {:id file-id :revn 3 :vern 1 :is-shared false :data (assoc data :tokens-lib tokens)})
             (await (async/wait-for-store store #(= 3 (get-in @store [:files file-id :revn]))
                                          "the obsolete revision cannot raise the minimum for the read"))
             (await (async/settle))
             (t/is (= {::dwl/library-change-effects 1 ::dwl/notify-sync-file 1} (frequencies @effects))
                   "neither discarded message can add its effects to the read")
             (t/is (nil? (:notification @store)))
             (t/is (= [file-id] (get-file-reads requests)))
             (finally (rx/dispose! sub)))))
       (read-file-response read)))))

(t/deftest ^:async ordinary-file-changes-that-arrive-out-of-order-read-the-current-file
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page-id  (uuid/next)
               shape-id (uuid/next)
               data     (thp/file-data page-id shape-id "Original")
               rename   (fn [revn name]
                          (file-change-msg {:file-id file-id :revn revn :revision-ids [(uuid/next)]
                                            :changes [(thp/rename page-id shape-id name)]}))
               contiguous (rename 1 "Contiguous peer")
               older    (rename 2 "Earlier peer")
               newer    (rename 3 "Later peer")
               name     #(thp/shape-name store file-id page-id shape-id)]
           (ptk/emit! store (thp/open-file file-id page-id data)
                      #(dps/file-base-loaded % {:id file-id :vern 0 :revn 0})
                      (dwntf/handle-file-change contiguous))
           (await (async/wait-for-store store #(= "Contiguous peer" (name)) "the contiguous edit applies"))
           (ptk/emit! store (dwntf/handle-file-change contiguous))
           (await (async/settle))
           (t/is (empty? (get-file-reads requests)))
           (ptk/emit! store (dwntf/handle-file-change newer) (dwntf/handle-file-change older))
           (t/is (= "Contiguous peer" (name)) "the deltas cannot overwrite the view out of order")
           (await (async/wait-for #(seq (get-file-reads requests))
                                  "the gap requests current data" {:signal requests$}))
           (rx/push! read {:id file-id :vern 0 :revn 3
                           :data (thp/file-data page-id shape-id "Later peer")})
           (await (async/wait-for-store store #(= "Later peer" (name)) "the server state is installed"))
           (ptk/emit! store (dwntf/handle-file-change older) (dwntf/handle-file-change newer))
           (await (async/settle))
           (t/is (= "Later peer" (name)))
           (t/is (= [file-id] (get-file-reads requests)) "the read also covers both replays")
           (t/is (not-any? (comp #{:update-file-v2} first) @requests))))
       (read-file-response read)))))

(t/deftest ^:async an-ordinary-library-change-that-arrives-late-reads-both-assets
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [library-id (uuid/next)
               first-id   (uuid/next)
               second-id  (uuid/next)
               older      (library-color first-id "Earlier peer")
               newer      (library-color second-id "Later peer")
               msg        (library-change-msg {:file-id library-id})
               change     (fn [revn color]
                            (dwntf/handle-library-change
                             (assoc msg :revn revn :changes [{:type :add-color :color color}])))]
           (ptk/emit! store
                      (load-linked-library file-id library-id (library-color (uuid/next) "Original")
                                           (:modified-at msg))
                      (change 9 newer))
           (await (async/wait-for-store store #(= "Later peer" (get-color-name store library-id second-id))
                                        "a forward gap on the team topic is valid"))
           (t/is (empty? (get-file-reads requests)))
           (ptk/emit! store (change 8 older))
           (await (async/wait-for #(seq (get-file-reads requests))
                                  "the unseen older asset requires a read" {:signal requests$}))
           (rx/push! read {:id library-id :vern 0 :revn 9
                           :data (assoc-in (library-data library-id newer) [:colors first-id] older)})
           (await (async/wait-for-store store #(= "Earlier peer" (get-color-name store library-id first-id))
                                        "the read installs the missing asset"))
           (t/is (= "Later peer" (get-color-name store library-id second-id)))
           (t/is (= [library-id] (get-file-reads requests)))
           (t/is (not-any? (comp #{:update-file-v2} first) @requests))))
       (read-file-response read)))))

(defn- ^:async unlink-during-library-read
  [result]
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [library-id (uuid/next)
               color      (library-color (uuid/next) "Peer")
               msg        (library-change-msg {:file-id library-id
                                               :changes [{:type :add-color :color color}]})]
           (ptk/emit! store
                      (load-linked-library file-id library-id color (:modified-at msg))
                      (dwntf/handle-library-change (assoc msg :revn 9))
                      (dwntf/handle-library-change (assoc msg :revn 8)))
           (await (async/wait-for #(seq (get-file-reads requests))
                                  "the older delta requests reconciliation" {:signal requests$}))
           (ptk/emit! store (dwl/unlink-file-from-library file-id library-id))
           (rx/push! read (if (keyword? result)
                            result
                            {:id library-id :vern 0 :revn 9 :data (library-data library-id color)}))
           (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                        "the detached read releases persistence"))
           (t/is (nil? (get-in @store [:files library-id])))
           (t/is (= file-id (:current-file-id @store)))))
       (fn [cmd _]
         (case cmd
           :get-file
           (->> read
                (rx/take 1)
                (rx/mapcat #(if (keyword? %)
                              (rx/throw (ex-info "Library read failed" {:type %}))
                              (rx/of %)))
                (rx/observe-on :async))

           :unlink-file-from-library
           (rx/of nil)

           :get-file-libraries
           (rx/of [])

           (rx/empty)))))))

(t/deftest ^:async unlink-drops-an-ordinary-library-read-result
  (await (unlink-during-library-read nil)))

(t/deftest ^:async unlink-drops-an-ordinary-library-transient-read-error
  (await (unlink-during-library-read :network)))

(t/deftest ^:async unlink-drops-an-ordinary-library-terminal-read-error
  (await (unlink-during-library-read :not-found)))

(t/deftest ^:async a-library-restore-refreshes-a-passive-consumer-when-vern-wraps
  (let [read (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{}}
       (await
        (thp/with-persistence
          (^:async fn [{:keys [file-id store requests requests$]}]
            (let [team-id    (uuid/next)
                  library-id (uuid/next)
                  color-id   (uuid/next)
                  original   (library-color color-id "Original")
                  restored   (library-color color-id "Restored")
                  notice     {:type :library-restored :topic team-id :file-id library-id
                              :revn 7 :vern -2147483648}]
              (ptk/emit! store
                         #(assoc % :current-team-id team-id)
                         (load-linked-library file-id library-id original (ct/now) 2147483647)
                         (dwntf/handle-library-restored (assoc notice :topic (uuid/next)))
                         (dwntf/handle-library-restored (assoc notice :file-id (uuid/next)))
                         (dwntf/handle-library-restored (assoc notice :file-id file-id)))
              (await (async/settle))
              (t/is (empty? (get-file-reads requests)))
              (ptk/emit! store (#'dwntf/process-message notice team-id (:workspace-load-id @store)))
              (await (async/wait-for #(seq (get-file-reads requests)) "the restore triggers a read"
                                     {:signal requests$}))
              (t/is (= "no-store"
                       (some (fn [[cmd params]] (when (= :get-file cmd) (::rp/cache (meta params)))) @requests)))
              (t/is (= "Original" (get-color-name store library-id color-id)))
              (rx/push! read {:id library-id :revn 7 :vern -2147483648 :data (library-data library-id restored)})
              (await (async/wait-for-store store #(= -2147483648 (get-in @store [:files library-id :vern]))
                                           "the restored library is installed"))
              (t/is (= 7 (get-in @store [:files library-id :revn])))
              (t/is (= file-id (get-in @store [:files library-id :library-of])))
              (t/is (= "Restored" (get-color-name store library-id color-id)))
              (ptk/emit! store
                         (@#'dwntf/process-message (assoc notice :revn 6 :vern 2147483647))
                         (dwntf/handle-library-change
                          (library-change-msg {:file-id library-id :revn 6 :vern 2147483647
                                               :changes [{:type :add-color :color original}]})))
              (await (async/settle))
              (t/is (= "Restored" (get-color-name store library-id color-id)))
              (ptk/emit! store
                         (dwntf/handle-library-change
                          (library-change-msg {:file-id library-id :revn 8 :vern -2147483648
                                               :changes [{:type :mod-color :color (library-color color-id "After")}]})))
              (await (async/wait-for-store store #(= "After" (get-color-name store library-id color-id))
                                           "later edits on the installed version apply normally"))
              (t/is (= [library-id] (get-file-reads requests)) "older notices do not start another read")
              (t/is (dps/terminal-status? (:persistence @store)))))
          (read-file-response read)))))))

(defn- ^:async restore-library-during-post
  [outcome]
  (let [save (rx/subject)
        read (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{}}
       (await
        (thp/with-persistence
          (^:async fn [{:keys [file-id store requests requests$]}]
            (let [team-id    (uuid/next)
                  library-id (uuid/next)
                  color-id   (uuid/next)
                  original   (library-color color-id "Original")
                  restored   (library-color color-id "Restored")
                  commit     (thp/local-commit library-id
                                               {:redo-changes [{:type :add-color :color original}]})
                  posts      #(filter (comp #{:update-file-v2} first) @requests)]
              (ptk/emit! store #(assoc % :current-team-id team-id)
                         (load-linked-library file-id library-id original (ct/now))
                         commit ::dps/force-persist)
              (await (async/wait-for #(seq (posts)) "the library edit is sent" {:signal requests$}))
              (ptk/emit! store (dwntf/handle-library-restored
                                {:topic team-id :file-id library-id :revn 8 :vern 10}))
              (await (async/settle))
              (t/is (empty? (get-file-reads requests)) "the restore waits for the active POST")
              (rx/push! save (case outcome
                               :accepted (thp/save-response 6)
                               :conflict (ex-info "The file version changed"
                                                  {:type :validation :code :vern-conflict})))
              (await (async/wait-for #(seq (get-file-reads requests)) "the restore starts its read"
                                     {:signal requests$}))
              (rx/push! read {:id library-id :revn 8 :vern 10 :data (library-data library-id restored)})
              (await (async/wait-for-store store #(and (= 10 (get-in @store [:files library-id :vern]))
                                                       (dps/terminal-status? (:persistence @store)))
                                           "the restored library installs and the queue settles"))
              (t/is (= "Restored" (get-color-name store library-id color-id)))
              (t/is (= 1 (count (posts))) "the old write is not sent again")))
          (fn [cmd _]
            (->> (case cmd
                   :update-file-v2 save
                   :get-file read
                   :get-file-object-thumbnails (rx/of {})
                   (rx/empty))
                 (rx/take 1)
                 (rx/mapcat #(if (instance? cljs.core/ExceptionInfo %) (rx/throw %) (rx/of %)))
                 (rx/observe-on :async)))))))))

(t/deftest ^:async a-library-restore-does-not-resend-a-confirmed-post
  (await (restore-library-during-post :accepted)))

(t/deftest ^:async a-library-restore-recovers-a-post-version-conflict
  (await (restore-library-during-post :conflict)))

(defn- ^:async restore-during-library-load
  [initial-current?]
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [load-id    (uuid/next)
               team-id    (uuid/next)
               library-id (uuid/next)
               color-id   (uuid/next)
               original   {:id library-id :revn 1 :vern 0
                           :data (library-data library-id (library-color color-id "Original"))}
               restored   {:id library-id :revn 2 :vern 1
                           :data (library-data library-id (library-color color-id "Restored"))}
               link-id    [load-id (uuid/next)]
               scope      {:library-consumer file-id :load-id load-id :library-link-id link-id}
               loaded     (partial dps/linked-library-loaded scope)]
           (ptk/emit! store
                      #(assoc % :workspace-load-id load-id :current-team-id team-id)
                      (dwl/libraries-fetched file-id load-id [{:id library-id :library-link-id link-id}] {})
                      (dwntf/handle-library-restored
                       {:topic team-id :file-id library-id :revn 2 :vern 1}))
           (ptk/emit! store (loaded (if initial-current? restored original)))
           (when-not initial-current?
             (await (async/wait-for #(seq (get-file-reads requests))
                                    "an old initial load triggers recovery" {:signal requests$}))
             (t/is (nil? (get-in @store [:files library-id :data])))
             (rx/push! read restored))
           (await (async/wait-for-store store #(= 1 (get-in @store [:files library-id :vern]))
                                        "the restored library is installed"))
           (ptk/emit! store (loaded original))
           (await (async/settle))
           (t/is (= "Restored" (get-color-name store library-id color-id))
                 "a late load cannot undo the restore")
           (t/is (= (if initial-current? [] [library-id])
                    (get-file-reads requests)))))
       (read-file-response read)))))

(t/deftest ^:async an-outdated-library-load-cannot-overwrite-a-restore
  (await (restore-during-library-load false)))

(t/deftest ^:async a-library-load-that-covers-the-restore-needs-no-extra-read
  (await (restore-during-library-load true)))

(defn- ^:async library-delta-during-restore-load
  [during-read?]
  (let [first-read (rx/subject)
        next-read  (rx/subject)
        reads      (atom 0)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [load-id    (uuid/next)
               team-id    (uuid/next)
               library-id (uuid/next)
               color-id   (uuid/next)
               link-id    [load-id (uuid/next)]
               scope      {:library-consumer file-id :load-id load-id :library-link-id link-id}
               version    (fn [revn vern name]
                            {:id library-id :revn revn :vern vern
                             :data (library-data library-id (library-color color-id name))})
               delta      (fn [revn]
                            (dwntf/handle-library-change
                             (dissoc (library-change-msg
                                      {:file-id library-id :revn revn
                                       :changes [{:type :mod-color :color (library-color color-id "Delta")}]})
                                     :vern)))]
           (ptk/emit! store
                      #(assoc % :workspace-load-id load-id :current-team-id team-id)
                      (dwl/libraries-fetched file-id load-id [{:id library-id :library-link-id link-id}] {})
                      (dwntf/handle-library-restored {:topic team-id :file-id library-id :revn 2 :vern 1}))
           (when during-read?
             (ptk/emit! store (dps/linked-library-loaded scope (version 1 0 "Original")))
             (await (async/wait-for #(= 1 (count (get-file-reads requests)))
                                    "the stale initial load starts recovery" {:signal requests$})))
           (ptk/emit! store (delta 3) (delta 1))
           (if during-read?
             (rx/push! first-read (version 2 1 "Restored"))
             (ptk/emit! store (dps/linked-library-loaded scope (version 2 1 "Restored"))))
           (await (async/wait-for #(= (if during-read? 2 1) (count (get-file-reads requests)))
                                  "the announced revision needs a fresh read" {:signal requests$}))
           (t/is (nil? (get-in @store [:files library-id :data])))
           (rx/push! (if during-read? next-read first-read) (version 3 1 "Latest"))
           (await (async/wait-for-store store #(= "Latest" (get-color-name store library-id color-id))
                                        "the read installs the revision after the restore"))
           (t/is (every? #(= "no-store" (::rp/cache (meta (second %))))
                         (filter (comp #{:get-file} first) @requests)))))
       (fn [cmd _]
         (case cmd
           :get-file (->> (if (= 1 (swap! reads inc)) first-read next-read)
                          (rx/take 1)
                          (rx/observe-on :async))
           (rx/empty)))))))

(t/deftest ^:async a-delta-before-the-initial-library-load-raises-the-restore-minimum
  (await (library-delta-during-restore-load false)))

(t/deftest ^:async a-delta-during-the-first-library-recovery-read-raises-the-restore-minimum
  (await (library-delta-during-restore-load true)))

(defn- ^:async library-delta-before-restore-notice
  [{:keys [initial-before-notice relink reopen]}]
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [load-id    (uuid/next)
               team-id    (uuid/next)
               library-id (uuid/next)
               color-id   (uuid/next)
               link-id    [load-id (uuid/next)]
               register   (fn [link-id]
                            (dwl/libraries-fetched file-id (first link-id) [{:id library-id :library-link-id link-id}] {}))
               scope      (fn [link-id] {:library-consumer file-id :load-id (first link-id) :library-link-id link-id})
               version    (fn [revn name]
                            {:id library-id :revn revn :vern 1
                             :data (library-data library-id (library-color color-id name))})
               delta      (fn [revn]
                            (dwntf/handle-library-change
                             (cond-> (library-change-msg
                                      {:file-id library-id :revn revn :vern 1
                                       :changes [{:type :mod-color :color (library-color color-id "Delta")}]})
                               (not initial-before-notice) (dissoc :vern))))
               notice     (dwntf/handle-library-restored {:topic team-id :file-id library-id :revn 2 :vern 1})
               initial    (fn [link-id] (dps/linked-library-loaded (scope link-id) (version 2 "Restored")))]
           (ptk/emit! store #(assoc % :workspace-load-id load-id :current-team-id team-id)
                      (register link-id) (delta 3) (delta 1))
           (t/is (empty? (get-file-reads requests)) "a delta alone does not start restore recovery")
           (if (or relink reopen)
             (let [next-opening (if reopen (uuid/next) load-id)
                   next-link [next-opening (uuid/next)]]
               (ptk/emit! store (dwl/cleanup-unlinked-libraries file-id load-id {library-id link-id} {} [])
                          #(assoc % :workspace-load-id next-opening)
                          (register next-link) notice (initial next-link))
               (await (async/wait-for-store store #(= 2 (get-in @store [:files library-id :revn]))
                                            "the new link installs without the old minimum"))
               (t/is (empty? (get-file-reads requests))))
             (do
               (if initial-before-notice
                 (do
                   (ptk/emit! store (initial link-id))
                   (t/is (= "Restored" (get-color-name store library-id color-id)))
                   (ptk/emit! store notice))
                 (ptk/emit! store notice (initial link-id)))
               (await (async/wait-for #(= [library-id] (get-file-reads requests))
                                      "the late restore notice recovers the observed revision"
                                      {:signal requests$}))
               (t/is (= "no-store" (::rp/cache (meta (second (last @requests))))))
               (rx/push! read (version 3 "Latest"))
               (await (async/wait-for-store store #(= 3 (get-in @store [:files library-id :revn]))
                                            "the GET installs the observed revision"))
               (t/is (= "Latest" (get-color-name store library-id color-id)))))))
       (read-file-response read)))))

(t/deftest ^:async a-library-delta-before-the-restore-notice-raises-the-initial-load-minimum
  (await (library-delta-before-restore-notice {})))

(t/deftest ^:async a-library-load-before-the-restore-notice-keeps-the-observed-minimum
  (await (library-delta-before-restore-notice {:initial-before-notice true})))

(t/deftest ^:async a-library-relink-does-not-inherit-the-observed-minimum
  (await (library-delta-before-restore-notice {:relink true})))

(t/deftest ^:async a-new-workspace-opening-does-not-inherit-the-library-minimum
  (await (library-delta-before-restore-notice {:reopen true})))

(defn- ^:async relink-during-ordinary-library-read
  [old-outcome]
  (let [reads      [(rx/subject) (rx/subject)]
        calls      (atom 0)
        linked     (atom nil)
        link-file  (atom nil)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [load-id    (uuid/next)
               team-id    (uuid/next)
               library-id (uuid/next)
               color-id   (uuid/next)
               file       (fn [revn vern name]
                            {:id library-id :revn revn :vern vern
                             :data (library-data library-id (library-color color-id name))})
               old-link   [load-id (uuid/next)]
               scope      {:library-consumer file-id :load-id load-id :library-link-id old-link}
               delta      (library-change-msg {:file-id library-id :revn 6 :changes []})
               path       [:persistence :reconciliations library-id]]
           (ptk/emit! store #(assoc % :workspace-load-id load-id :current-team-id team-id)
                      (dwl/libraries-fetched file-id load-id [{:id library-id :library-link-id old-link}] {})
                      (dps/linked-library-loaded scope (file 5 0 "Before unlink"))
                      (dwntf/handle-library-change (assoc delta :revn 7))
                      (dwntf/handle-library-change delta))
           (await (async/wait-for #(= 1 (count (get-file-reads requests)))
                                  "the original link starts an ordinary read" {:signal requests$}))
           (let [old-request (get-in @store path)]
             (ptk/emit! store (dwl/unlink-file-from-library file-id library-id))
             (await (async/wait-for-store store #(nil? (get-in @store [:files library-id]))
                                          "the old link is removed"))
             (reset! link-file (file 8 0 "Relinked"))
             (ptk/emit! store (dwl/link-file-to-library file-id library-id))
             (await (async/wait-for-store store #(= "Relinked" (get-color-name store library-id color-id))
                                          "the new link loads"))
             (ptk/emit! store (dwntf/handle-library-restored
                               {:topic team-id :file-id library-id :revn 9 :vern 1}))
             (await (async/wait-for #(= 3 (count (get-file-reads requests)))
                                    "the new link starts its own restore read" {:signal requests$}))
             (let [new-link    (get-in @store [:files library-id :library-link-id])
                   new-request (get-in @store path)
                   completed   (async/observe
                                (->> (ptk/input-stream store)
                                     (rx/filter (ptk/type? ::dps/reconciliation-result))
                                     (rx/take 1)))]
               (t/is (= old-link (:library-link-id old-request)))
               (t/is (= new-link (:library-link-id new-request)))
               (t/is (not= (:token old-request) (:token new-request)))
               (rx/push! (first reads) (if old-outcome old-outcome (file 99 1 "Obsolete")))
               (await completed)
               (await (async/settle))
               (t/is (= new-request (get-in @store path)))
               (t/is (= "Relinked" (get-color-name store library-id color-id)))
               (rx/push! (second reads) (file 9 1 "Restored"))
               (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                            "only the new read settles persistence"))
               (t/is (= "Restored" (get-color-name store library-id color-id)))
               (t/is (= [library-id library-id library-id] (get-file-reads requests)))))))
       (fn [command params]
         (case command
           :get-file
           (let [source (case (swap! calls inc)
                          1 (first reads)
                          2 (rx/of @link-file)
                          3 (second reads))]
             (t/is (= "no-store" (::rp/cache (meta params))))
             (->> source
                  (rx/take 1)
                  (rx/mapcat #(if (keyword? %)
                                (rx/throw (ex-info "Obsolete library read failed" {:type %}))
                                (rx/of %)))
                  (rx/observe-on :async)))

           :unlink-file-from-library
           (rx/of nil)

           :link-file-to-library
           (do (reset! linked (:library-id params)) (rx/of []))

           :get-file-libraries
           (rx/of (if @linked [{:id @linked :is-indirect false}] []))

           :get-file-object-thumbnails
           (rx/of {})

           (rx/empty)))))))

(t/deftest ^:async an-old-ordinary-read-cannot-install-after-relink
  (await (relink-during-ordinary-library-read nil)))

(t/deftest ^:async an-old-ordinary-read-error-cannot-remove-the-relinked-read
  (await (relink-during-ordinary-library-read :not-found)))

(t/deftest ^:async the-newest-library-restore-supersedes-an-in-flight-read
  (let [reads [(rx/subject) (rx/subject)]
        calls (atom 0)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [team-id    (uuid/next)
               library-id (uuid/next)
               color-id   (uuid/next)
               synced-at  (ct/now)
               data       #(library-data library-id (library-color color-id %))
               notice     #(dwntf/handle-library-restored
                            {:topic team-id :file-id library-id :revn %1 :vern %2})]
           (ptk/emit! store
                      #(assoc % :current-team-id team-id)
                      (load-linked-library file-id library-id (library-color color-id "Original") synced-at)
                      #(assoc-in % [:files library-id :is-indirect] true)
                      (notice 7 100))
           (await (async/wait-for #(seq (get-file-reads requests)) "the first restore starts a read"
                                  {:signal requests$}))
           (ptk/emit! store (notice 8 10) (notice 7 100))
           (rx/push! (first reads) {:id library-id :revn 7 :vern 100 :data (data "First restore")})
           (await (async/wait-for #(= 2 (count (get-file-reads requests))) "the read covers the new minimum"
                                  {:signal requests$}))
           (t/is (= "Original" (get-color-name store library-id color-id)))
           (rx/push! (second reads) {:id library-id :revn 8 :vern 10 :data (data "Second restore")})
           (await (async/wait-for-store store #(= 8 (get-in @store [:files library-id :revn]))
                                        "the most recent restore installs"))
           (ptk/emit! store (notice 7 100))
           (await (async/settle))
           (t/is (= "Second restore" (get-color-name store library-id color-id)))
           (t/is (= {:library-of file-id :synced-at synced-at :is-indirect true}
                    (select-keys (get-in @store [:files library-id]) [:library-of :synced-at :is-indirect])))
           (t/is (= [library-id library-id] (get-file-reads requests)))))
       (fn [cmd _]
         (case cmd
           :get-file (->> (nth reads (dec (swap! calls inc))) (rx/take 1) (rx/observe-on :async))
           :get-file-object-thumbnails (rx/of {})
           (rx/empty)))))))

(t/deftest ^:async a-legacy-library-delta-cannot-hide-an-earlier-restore-notice
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [team-id    (uuid/next)
               library-id (uuid/next)
               color-id   (uuid/next)
               original   (library-color color-id "Original")
               restored   (library-color color-id "Restored")]
           (ptk/emit! store
                      #(assoc % :current-team-id team-id)
                      (load-linked-library file-id library-id original (ct/now))
                      (dwntf/handle-library-change
                       (dissoc (library-change-msg {:file-id library-id :revn 9
                                                    :changes [{:type :add-color :color original}]})
                               :vern)))
           (await (async/wait-for-store store #(= 9 (get-in @store [:files library-id :revn]))
                                        "the legacy delta arrives before the restore notice"))
           (ptk/emit! store (dwntf/handle-library-restored
                             {:topic team-id :file-id library-id :revn 8 :vern 1}))
           (await (async/wait-for #(seq (get-file-reads requests)) "the legacy delta cannot prove the base"
                                  {:signal requests$}))
           (rx/push! read {:id library-id :revn 9 :vern 1 :data (library-data library-id restored)})
           (await (async/wait-for-store store #(= 1 (get-in @store [:files library-id :vern]))
                                        "the read installs the restored version"))
           (t/is (= "Restored" (get-color-name store library-id color-id)))))
       (read-file-response read)))))

(defn- get-fallback-scenario
  [file-id]
  (let [page-id  (uuid/next)
        shape-id (uuid/next)
        child-id (uuid/next)
        child    (cts/setup-shape {:id child-id :type :rect :name "New"
                                   :parent-id uuid/zero :frame-id uuid/zero})
        original (thp/file-data page-id shape-id "Original")
        edit     {:type :add-obj :id child-id :page-id page-id :obj child
                  :parent-id uuid/zero :frame-id uuid/zero}
        repair   [(thp/set-attr page-id uuid/zero :shapes [shape-id])
                  (thp/rename page-id shape-id "Repaired")]
        common   {:file-id file-id :profile-id (uuid/next) :topic file-id}]
    {:page-id page-id :shape-id shape-id :children [shape-id child-id]
     :open (thp/open-file file-id page-id original)
     :file {:id file-id :revn 2 :vern 0
            :data (-> (thp/add-shape original page-id child)
                      (assoc-in [:pages-index page-id :objects shape-id :name] "Repaired"))}
     :repair-msg (file-change-msg (assoc common :revn 1 :changes repair :repaired true
                                         :session-id #uuid "a11c0de5-0000-4000-8000-000000000001"
                                         :revision-ids [(uuid/next)]))
     :edit-msg (file-change-msg (assoc common :revn 2 :changes [edit] :revision-ids [(uuid/next)]))}))

(t/deftest ^:async a-late-fallback-repair-does-not-drop-a-child-added-by-the-edit
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [{:keys [page-id shape-id children open file repair-msg edit-msg]} (get-fallback-scenario file-id)]
           (ptk/emit! store open (dwntf/handle-file-change edit-msg))
           (await (async/wait-for #(seq (get-file-reads requests))
                                  "the edit ahead of the repair requests the current file" {:signal requests$}))
           (ptk/emit! store (dwntf/handle-file-change repair-msg))
           (t/is (= [shape-id] (thp/shape-attr store file-id page-id uuid/zero :shapes))
                 "neither delta is installed on an unproven base")
           (t/is (= "Original" (thp/shape-name store file-id page-id shape-id)))
           (rx/push! read file)
           (await (async/wait-for-store store #(= "Repaired" (thp/shape-name store file-id page-id shape-id))
                                        "the current server state is installed"))
           (t/is (= children (thp/shape-attr store file-id page-id uuid/zero :shapes)))
           (t/is (= dps/file-repaired-tag (get-in @store [:notification :tag])))
           (ptk/emit! store (ntf/hide :tag dps/file-repaired-tag)
                      (dwntf/handle-file-change repair-msg))
           (await (async/settle))
           (t/is (nil? (:notification @store)) "the read already announced this repair")
           (t/is (= [file-id] (get-file-reads requests)))))
       (read-file-response read)))))

(t/deftest ^:async a-repair-covered-by-a-recovery-read-still-notifies-once
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page-id (uuid/next)
               shape-id (uuid/next)
               data    (thp/file-data page-id shape-id "Original")
               message #(dwntf/handle-file-change (file-change-msg (assoc % :file-id file-id)))
               repair  {:revn 4 :repaired true :repair-base-revn 2
                        :revision-ids [(uuid/next) (uuid/next)]
                        :changes [(thp/rename page-id shape-id "Repaired")]}
               later   {:revn 5 :revision-ids [(uuid/next)]
                        :changes [(thp/rename page-id shape-id "Later peer")]}]
           (ptk/emit! store (thp/open-file file-id page-id data)
                      #(-> %
                           (assoc :workspace-load-id (uuid/next))
                           (assoc-in [:files file-id :revn] 2)
                           (dps/file-base-loaded {:id file-id :vern 0 :revn 2}))
                      (message later))
           (await (async/wait-for #(seq (get-file-reads requests))
                                  "the gap starts a recovery read" {:signal requests$}))
           (rx/push! read {:id file-id :vern 0 :revn 5
                           :data (thp/file-data page-id shape-id "Later peer")})
           (await (async/wait-for-store store #(= "Later peer" (thp/shape-name store file-id page-id shape-id))
                                        "the read installs the newer value"))
           (ptk/emit! store (message (assoc repair :revn 2 :repair-base-revn 0))
                      (message (assoc repair :vern 1)))
           (await (async/settle))
           (t/is (nil? (:notification @store)) "initially covered and other-version repairs stay silent")
           (ptk/emit! store (message repair))
           (await (async/settle))
           (t/is (= dps/file-repaired-tag (get-in @store [:notification :tag]))
                 "the late repair still notifies")
           (ptk/emit! store (ntf/hide :tag dps/file-repaired-tag) (message repair))
           (await (async/settle))
           (t/is (nil? (:notification @store)) "the same repair does not show again after dismissal")
           (t/is (= "Later peer" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= [file-id] (get-file-reads requests)))
           (t/is (not-any? (comp #{:update-file-v2} first) @requests))))
       (read-file-response read)))))

(t/deftest ^:async contiguous-fallback-rows-apply-in-order-and-a-known-repair-is-ignored
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id store requests]}]
       (let [{:keys [page-id shape-id children open repair-msg edit-msg]} (get-fallback-scenario file-id)
             notices (atom 0)
             sub     (->> (ptk/input-stream store)
                          (rx/filter (ptk/type? ::dps/notify-repaired))
                          (rx/subs! (fn [_] (swap! notices inc))))]
         (try
           (ptk/emit! store open (dwntf/handle-file-change repair-msg))
           (await (async/wait-for-store store #(= 1 @notices) "the repair applies and notifies"))
           (t/is (= "Repaired" (thp/shape-name store file-id page-id shape-id)))
           (ptk/emit! store (dwntf/handle-file-change edit-msg))
           (await (async/wait-for-store store #(= 2 (get-in @store [:files file-id :revn]))
                                        "the edit applies after the repair"))
           (ptk/emit! store (dwntf/handle-file-change repair-msg))
           (await (async/settle))
           (t/is (= children (thp/shape-attr store file-id page-id uuid/zero :shapes)))
           (t/is (= 1 @notices))
           (t/is (empty? (get-file-reads requests)))
           (finally (rx/dispose! sub))))))))

(t/deftest ^:async a-single-repaired-revision-applies-both-deltas-in-order
  (await
   (thp/with-persistence
     (^:async fn [{:keys [file-id store requests]}]
       (let [{:keys [page-id shape-id children open repair-msg edit-msg]} (get-fallback-scenario file-id)
             message (update repair-msg :changes into (:changes edit-msg))]
         (ptk/emit! store open (dwntf/handle-file-change message))
         (await (async/wait-for-store store #(= dps/file-repaired-tag (get-in @store [:notification :tag]))
                                      "the peer applies and announces the repaired revision"))
         (t/is (= 1 (get-in @store [:files file-id :revn])))
         (t/is (= "Repaired" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= children (thp/shape-attr store file-id page-id uuid/zero :shapes)))
         (ptk/emit! store (ntf/hide :tag dps/file-repaired-tag)
                    (dwntf/handle-file-change message))
         (await (async/settle))
         (t/is (nil? (:notification @store)))
         (t/is (empty? (get-file-reads requests))))))))

(t/deftest a-file-repair-needs-more-than-the-latest-revision-number
  (let [message {:revn 3 :repaired true :revision-ids [(uuid/next)]}
        base    (porder/loaded 0 0)
        gap     (porder/applied base {:revn 2 :revision-ids [(uuid/next)]})]
    (t/is (= :reconcile (porder/decision base message false)) "the predecessor has not arrived")
    (t/is (= :reconcile (porder/decision gap message false)) "the predecessor has an earlier gap")))

(t/deftest recovery-keeps-a-bounded-history-of-announced-repairs
  (let [repairs (mapv (fn [revn] [revn (uuid/next)]) (range 1 140))
        order   (-> (porder/loaded 0 0)
                    (porder/announce-repairs repairs)
                    (porder/recovered 200))]
    (t/is (< (count (:announced-repairs order)) (count repairs)))
    (t/is (porder/announced-repair? order (first repairs)) "older duplicates stay retired")
    (t/is (porder/announced-repair? order (peek repairs)) "recent repairs keep their row identity")
    (t/is (not (porder/announced-repair? order [139 (uuid/next)])))
    (t/is (porder/recovered-repair? order [150 (uuid/next)]))))

(t/deftest ^:async a-library-gap-is-valid-but-a-late-aggregate-reads-the-current-library
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [library-id (uuid/next)
               color-id   (uuid/next)
               newest    (library-color color-id "Later peer")
               msg       (library-change-msg {:file-id library-id})]
           (ptk/emit! store (load-linked-library file-id library-id (library-color color-id "Original")
                                                 (:modified-at msg))
                      (dwntf/handle-library-change
                       (assoc msg :revn 9 :revision-ids [(uuid/next)]
                              :changes [{:type :mod-color :color newest}])))
           (await (async/wait-for-store store #(= "Later peer" (get-color-name store library-id color-id))
                                        "the library topic may skip unreported revisions"))
           (t/is (empty? (get-file-reads requests)))

           (ptk/emit! store
                      (dwntf/handle-library-change
                       (assoc msg :revn 8 :repair-base-revn 6 :repaired true
                              :revision-ids [(uuid/next) (uuid/next)]
                              :changes [{:type :mod-color :color (library-color color-id "Older repair")}])))
           (await (async/wait-for #(seq (get-file-reads requests))
                                  "the late aggregate requests a fresh library" {:signal requests$}))
           (t/is (= "Later peer" (get-color-name store library-id color-id))
                 "the repair is not applied while the read is in flight")

           (rx/push! read {:id library-id :vern 0 :revn 10 :data (library-data library-id newest)})
           (await (async/wait-for-store store #(= 10 (get-in @store [:files library-id :revn]))
                                        "the fresh library is installed"))
           (t/is (= "Later peer" (get-color-name store library-id color-id)))
           (t/is (= [library-id] (get-file-reads requests)))))
       (read-file-response read)))))

(t/deftest ^:async library-fallback-repairs-allow-forward-gaps-but-not-late-rows
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [library-id (uuid/next)
               color-id   (uuid/next)
               newest     (library-color color-id "Later peer")
               msg        (library-change-msg {:file-id library-id})]
           (ptk/emit! store (load-linked-library file-id library-id (library-color color-id "Original")
                                                 (:modified-at msg))
                      (dwntf/handle-library-change
                       (assoc msg :revn 8 :repaired true
                              :changes [{:type :mod-color :color (library-color color-id "First repair")}])))
           (await (async/wait-for-store store #(= "First repair" (get-color-name store library-id color-id))
                                        "a filtered library may miss earlier revisions"))
           (ptk/emit! store
                      (dwntf/handle-library-change
                       (assoc msg :revn 10 :changes [{:type :mod-color :color newest}])))
           (await (async/wait-for-store store #(= "Later peer" (get-color-name store library-id color-id))
                                        "a normal library gap needs no read, even after a repair"))
           (t/is (empty? (get-file-reads requests)))

           (ptk/emit! store
                      (dwntf/handle-library-change
                       (assoc msg :revn 9 :repaired true
                              :changes [{:type :mod-color :color (library-color color-id "Late repair")}])))
           (await (async/wait-for #(seq (get-file-reads requests))
                                  "a late repair requests the current library" {:signal requests$}))
           (t/is (= "Later peer" (get-color-name store library-id color-id)))
           (rx/push! read {:id library-id :vern 0 :revn 11 :data (library-data library-id newest)})
           (await (async/wait-for-store store #(= 11 (get-in @store [:files library-id :revn]))
                                        "the updated library data is installed"))
           (t/is (= "Later peer" (get-color-name store library-id color-id)))
           (t/is (= [library-id] (get-file-reads requests)))))
       (read-file-response read)))))

(t/deftest ^:async an-older-ordinary-library-change-cannot-overwrite-an-applied-aggregate
  (let [read (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [library-id (uuid/next)
               color-id   (uuid/next)
               repaired   (library-color color-id "Repaired")
               msg        (library-change-msg {:file-id library-id})]
           (ptk/emit! store (load-linked-library file-id library-id (library-color color-id "Original")
                                                 (:modified-at msg))
                      (dwntf/handle-library-change
                       (assoc msg :revn 9 :repair-base-revn 7 :repaired true
                              :revision-ids [(uuid/next) (uuid/next)]
                              :changes [{:type :mod-color :color repaired}])))
           (await (async/wait-for-store store #(= "Repaired" (get-color-name store library-id color-id))
                                        "the aggregate applies after a gap in the library topic"))
           (t/is (empty? (get-file-reads requests)))

           ;; Revision 7 was not part of the aggregate, and was unseen.
           (ptk/emit! store
                      (dwntf/handle-library-change
                       (assoc msg :revn 7 :revision-ids [(uuid/next)]
                              :changes [{:type :mod-color :color (library-color color-id "Older peer")}])))
           (await (async/wait-for #(seq (get-file-reads requests))
                                  "the older delta is reconciled without applying it" {:signal requests$}))
           (t/is (= "Repaired" (get-color-name store library-id color-id)))

           (rx/push! read {:id library-id :vern 0 :revn 10 :data (library-data library-id repaired)})
           (await (async/wait-for-store store #(= 10 (get-in @store [:files library-id :revn]))
                                        "the reconciliation preserves the repair"))
           (t/is (= "Repaired" (get-color-name store library-id color-id)))
           (t/is (= [library-id] (get-file-reads requests)))))
       (read-file-response read)))))

(t/deftest ^:async an-ordered-delta-publishes-its-author-and-changes-once-after-installing
  (await
   (with-reconnect-subscription
     {}
     (^:async fn [{:keys [store file-id page-id shape-id requests]}]
       (let [author  (uuid/next)
             changes [(thp/rename page-id shape-id "Peer edit")]
             message (websocket-message
                      (file-change-msg {:file-id file-id :topic file-id :session-id author
                                        :revision-ids [(uuid/next)] :changes changes}))
             seen    (atom [])
             sub     (->> (ptk/input-stream store)
                          (rx/filter (ptk/type? ::dch/remote-changes-applied))
                          (rx/subs! #(swap! seen conj [@% (thp/shape-name store file-id page-id shape-id)])))]
         (try
           (ptk/emit! store message)
           (await (async/wait-for-store store #(seq @seen) "the accepted delta signals its consumers"))
           (ptk/emit! store message)
           (await (async/settle))
           (t/is (= [[{:file-id file-id :session-id author :source :remote :redo-changes changes}
                      "Peer edit"]]
                    @seen))
           (t/is (empty? @requests))
           (finally
             (rx/dispose! sub))))))))

(defn- restored-events
  "Events the watch of `handle-file-restored` emits for `msg` on `state`."
  [state msg]
  (let [events (atom [])]
    (-> (async/observe (ptk/watch (dwntf/handle-file-restored msg) state nil)
                       :on-next #(swap! events conj %))
        (.then (fn [_] @events)))))

(t/deftest ^:async an-older-restore-notice-does-not-reopen-the-current-file
  (await
   (mock/with-mocks*
     {cf/flags #{}}
     (let [file-id (uuid/next)
           state   {:current-file-id file-id
                    :files {file-id {:id file-id :vern 2 :revn 8}}}
           events  (await (restored-events state {:type :file-restored
                                                  :file-id file-id
                                                  :session-id (uuid/next)
                                                  :vern 1
                                                  :revn 6}))]
       (t/is (= [::dps/reconcile-file] (mapv ptk/type events)))
       (t/is (= state (reduce #(ptk/update %2 %1) state events)))))))

(t/deftest ^:async a-peer-restore-passes-the-revision-and-wrapped-vern-to-persistence
  (await
   (mock/with-mocks*
     {cf/flags #{}
      dps/reconcile-restored-file (mock/stub (fn [details _] (ptk/data-event ::restore-details details)))}
     (let [file-id    (uuid/next)
           profile-id (uuid/next)
           created-at (ct/now)
           state      {:current-file-id file-id
                       :files {file-id {:id file-id :vern 2147483647 :revn 6}}
                       :profiles {profile-id {:id profile-id :fullname "Ada"}}}
           events     (await (restored-events state {:type :file-restored
                                                     :topic file-id
                                                     :file-id file-id
                                                     :session-id (uuid/next)
                                                     :profile-id profile-id
                                                     :label "Hand-off v2"
                                                     :created-at created-at
                                                     :vern -2147483648
                                                     :revn 7}))]
       (t/is (= [::restore-details] (mapv ptk/type events)))
       (t/is (= {:file-id file-id :vern -2147483648 :revn 7
                 :fullname "Ada" :label "Hand-off v2" :date created-at}
                @(first events)))))))

(t/deftest ^:async a-restore-of-the-loaded-version-does-nothing
  (let [file-id (uuid/next)
        state   {:current-file-id file-id
                 :files {file-id {:id file-id :vern 2}}}
        events  (await (restored-events state {:type :file-restored
                                               :file-id file-id
                                               :session-id (uuid/next)
                                               :vern 2}))]
    (t/is (= [::dps/reconcile-file] (mapv ptk/type events)))
    (t/is (= state (reduce #(ptk/update %2 %1) state events)))))

(t/deftest ^:async an-unversioned-restore-notice-tells-the-user-only-after-installing
  (let [response (rx/subject)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [store file-id requests requests$]}]
         (let [page-id  (uuid/next)
               shape-id (uuid/next)
               load-id  (uuid/next)]
           (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Live"))
                      #(assoc % :workspace-load-id load-id)
                      (dwntf/handle-file-restored {:type :file-restored :file-id file-id
                                                   :vern 1 :session-id (uuid/next)}))
           (await (async/wait-for #(= [file-id] (get-file-reads requests)) "the notice requests a read"
                                  {:signal requests$}))
           (t/is (nil? (::modal/modal @store)))
           (rx/push! response {:id file-id :vern 1 :revn 1
                               :data (thp/file-data page-id shape-id "Restored")})
           (await (async/wait-for-store store #(= :file-restored (get-in @store [::modal/modal :type]))
                                        "the replacement opens the modal"))
           (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id)))
           (t/is (nil? (get-in @store [::modal/modal :props :fullname])))))
       (read-file-response response)))))

(t/deftest ^:async catch-up-routes-a-real-restore-notice-through-persistence
  (await
   (mock/with-mocks*
     {cf/flags                   #{:file-catch-up}
      dps/reconcile-restored-file (mock/stub (fn [details load-id]
                                               (ptk/data-event ::restore-details [details load-id])))}
     (let [file-id    (uuid/next)
           load-id    (uuid/next)
           profile-id (uuid/next)
           created-at (ct/now)
           state      {:current-file-id file-id
                       :workspace-load-id load-id
                       :files {file-id {:id file-id :vern 1}}
                       :profiles {profile-id {:id profile-id :fullname "Ada"}}}
           events     (await (restored-events state {:type :file-restored
                                                     :file-id file-id
                                                     :session-id (uuid/next)
                                                     :profile-id profile-id
                                                     :revn 8
                                                     :vern 2
                                                     :label "Hand-off v2"
                                                     :created-at created-at}))]
       (t/is (= [::restore-details] (mapv ptk/type events))
             "persistence coordinates reload and notice; neither starts directly")
       (t/is (= [{:file-id file-id :revn 8 :vern 2 :fullname "Ada" :label "Hand-off v2" :date created-at} load-id]
                (some #(when (ptk/type? ::restore-details %) @%) events)))))))

(defn- ^:async subscription-messages
  "Runs `scenario` with a store over `team-id`, `dws/send` and the pointer
  handler stubbed. `scenario` gets the store and a function that delivers
  a peer's pointer message for a file. Resolves to the messages sent over
  the websocket and the number of handled pointer messages."
  [team-id scenario]
  (let [sent    (atom [])
        handled (atom 0)
        result  (atom nil)
        store   (ptk/store {:state {:profile-id (uuid/next)
                                    :session-id (uuid/next)
                                    :teams {team-id {:id team-id}}}
                            :on-error #(t/is false (str %))})
        pointer (fn [file-id]
                  (ptk/emit! store (ptk/data-event ::dws/message
                                                   {:type :pointer-update
                                                    :topic file-id
                                                    :file-id file-id
                                                    :session-id (uuid/next)})))]
    (await
     (mock/with-mocks*
       {dws/send                    (mock/stub (fn [msg]
                                                 (swap! sent conj msg)
                                                 (ptk/data-event ::sent msg)))
        dwntf/handle-pointer-update (mock/stub (fn [_]
                                                 (swap! handled inc)
                                                 (ptk/data-event ::handled {})))}
       (try
         (await (scenario store pointer))
         ;; Taken before the store ends, which ends the subscriptions too
         (reset! result {:sent (mapv #(select-keys % [:type :file-id :page-id]) @sent)
                         :handled @handled})
         (finally
           (rx/dispose! store)))))
    @result))

(t/deftest ^:async workspace-producers-send-typed-transit-messages
  (let [team-id   (uuid/next)
        file-id   (uuid/next)
        page-id   (uuid/next)
        position  (gpt/point 42 23)
        viewport  (gpr/make-rect 0 0 800 600)
        frames    (atom [])
        errors    (atom [])
        previous  @dws/ws-conn
        socket    (reify websocket/IWebSocket
                    (-stream [_] nil)
                    (-send [_ frame] (swap! frames conj frame))
                    (-close [_] nil)
                    (-open? [_] true))
        store     (ptk/store {:state {:profile-id (uuid/next)
                                      :session-id (uuid/next)
                                      :current-page-id page-id
                                      :workspace-local {:zoom 1
                                                        :zoom-inverse 1
                                                        :vbox viewport
                                                        :vport viewport}
                                      :teams {team-id {:id team-id}}}
                              :on-error #(swap! errors conj %)})]
    (try
      (vreset! dws/ws-conn socket)
      (ptk/emit! store (dwntf/initialize team-id file-id))
      (await (async/wait-for #(>= (count @frames) 2) "initial subscriptions"))
      (ptk/emit! store (mse/->PointerEvent :viewport position false false false false nil))
      (await (async/wait-for #(>= (count @frames) 3) "pointer update"))
      (ptk/emit! store (dwntf/finalize file-id))
      (await (async/wait-for #(>= (count @frames) 4) "file unsubscribe"))
      (let [messages (mapv transit/decode-str @frames)
            by-type  (group-by :type messages)
            pointer  (first (get by-type :pointer-update))
            file-sub (first (get by-type :subscribe-file))
            team-sub (first (get by-type :subscribe-team))
            file-end (first (get by-type :unsubscribe-file))]
        (t/is (empty? @errors))
        (t/is (= file-id (:file-id file-sub) (:file-id file-end) (:file-id pointer)))
        (t/is (= team-id (:team-id team-sub)))
        (t/is (= page-id (:page-id pointer)))
        (t/is (every? uuid? [(:file-id file-sub) (:team-id team-sub)
                             (:file-id file-end) (:file-id pointer) (:page-id pointer)]))
        (t/is (= position (:position pointer)))
        (t/is (gpt/point? (:position pointer)))
        (t/is (= viewport (:vbox pointer) (:vport pointer)))
        (t/is (and (gpr/rect? (:vbox pointer)) (gpr/rect? (:vport pointer))))
        (t/is (= 1 (:zoom pointer) (:zoom-inverse pointer))))
      (finally
        (rx/dispose! store)
        (vreset! dws/ws-conn previous)))))

;; Scenario: the open file reloads three times (a peer's restore, the
;; restorer's own version reload, the rollback fallback), each starting a
;; new subscription, and then a peer's message arrives. Proves: one live
;; subscription per open file, so each message is handled once, and no
;; unsubscribe ends the server's subscription of the reloaded file.
(t/deftest ^:async a-reload-replaces-the-file-subscription
  (let [team-id (uuid/next)
        file-id (uuid/next)
        result  (await
                 (subscription-messages
                  team-id
                  (^:async fn [store pointer]
                    (ptk/emit! store
                               (dwntf/initialize team-id file-id)
                               (dwntf/initialize team-id file-id)
                               (dwntf/initialize team-id file-id))
                    (await (async/settle))
                    (pointer file-id)
                    (await (async/settle)))))]
    (t/is (= 1 (:handled result)) "the message is handled once")
    (t/is (= 3 (count (filter #(= :subscribe-file (:type %)) (:sent result)))))
    (t/is (not-any? #(= :unsubscribe-file (:type %)) (:sent result)))))

;; Scenario: the user leaves a file, and in another case opens another file
;; without leaving the first one. Proves: the subscription ends with an
;; unsubscribe of the file it was for, and the old file's messages are no
;; longer handled.
(t/deftest ^:async leaving-or-switching-files-ends-the-file-subscription
  (let [team-id (uuid/next)
        file-a  (uuid/next)
        file-b  (uuid/next)
        left    (await
                 (subscription-messages
                  team-id
                  (^:async fn [store _]
                    (ptk/emit! store
                               (dwntf/initialize team-id file-a)
                               (dwntf/finalize file-a))
                    (await (async/settle)))))
        switch  (await
                 (subscription-messages
                  team-id
                  (^:async fn [store pointer]
                    (ptk/emit! store
                               (dwntf/initialize team-id file-a)
                               (dwntf/initialize team-id file-b))
                    (await (async/settle))
                    (pointer file-a)
                    (pointer file-b)
                    (await (async/settle)))))]
    (t/is (= [{:type :unsubscribe-file :file-id file-a}]
             (filterv #(= :unsubscribe-file (:type %)) (:sent left))))
    (t/is (= [{:type :unsubscribe-file :file-id file-a}]
             (filterv #(= :unsubscribe-file (:type %)) (:sent switch))))
    (t/is (= 1 (:handled switch)) "only the new file's message is handled")))

(def ^:private editor-flags
  {:is-owner true :is-admin true :can-edit true})

(def ^:private read-only-owner-flags
  {:is-owner true :is-admin false :can-edit false})

(defn- ^:async refreshed-events
  "Every event a reconnect's permissions refresh emits on `state`, when
  the backend answers that `team-id` now has `permissions`."
  [state team-id permissions]
  (let [fetched (atom [])
        events  (atom [])]
    (await (mock/with-mocks*
             {rp/cmd! (mock/stub (fn [cmd params]
                                   (t/is (= :get-team cmd))
                                   (t/is (= {:id team-id} params))
                                   (rx/of {:id team-id :permissions permissions})))}
             (await (async/observe (ptk/watch (dwntf/refresh-team-permissions team-id) state (rx/empty))
                                   :on-next #(swap! fetched conj %)))))
    (t/is (= [::dwntf/apply-fetched-team-permissions] (mapv ptk/type @fetched)))
    (await (async/observe (ptk/watch (first @fetched) state (rx/empty))
                          :on-next #(swap! events conj %)))
    @events))

(defn- options-mode
  [events]
  (some #(when (= ::dwly/set-options-mode (ptk/type %))
           (get-in (ptk/update % {}) [:workspace-global :options-mode]))
        events))

;; Scenario: the open file's team made the user a read-only owner while
;; the socket was down, so the push was lost. Proves: the refresh after the
;; reconnect switches the open file to view and comment without a reload.
(t/deftest ^:async a-reconnect-applies-a-missed-downgrade
  (let [team-id (uuid/next)
        events  (await (refreshed-events {:current-team-id team-id
                                          :permissions editor-flags}
                                         team-id
                                         read-only-owner-flags))]
    (t/is (some #(= ::dc/change-team-permissions (ptk/type %)) events))
    (t/is (= :inspect (options-mode events)))
    (t/is (some #(= ::modal/hide-modal (ptk/type %)) events)
          "an open edition dialog closes")))

;; Scenario: editing came back while the socket was down. Proves: the
;; refresh after the reconnect switches the open file back to edition.
(t/deftest ^:async a-reconnect-applies-a-missed-upgrade
  (let [team-id (uuid/next)
        events  (await (refreshed-events {:current-team-id team-id
                                          :permissions read-only-owner-flags}
                                         team-id
                                         editor-flags))]
    (t/is (some #(= ::dc/change-team-permissions (ptk/type %)) events))
    (t/is (= :design (options-mode events)))))

(t/deftest ^:async a-reconnect-with-unchanged-permissions-does-nothing
  (let [team-id (uuid/next)
        events  (await (refreshed-events {:current-team-id team-id
                                          :permissions editor-flags}
                                         team-id
                                         editor-flags))]
    (t/is (empty? events))))

;; Scenario: a page of the open file is opened. Proves: the other sessions
;; of the file are told the page.
(t/deftest ^:async opening-a-page-tells-the-other-sessions
  (let [team-id (uuid/next)
        file-id (uuid/next)
        page-id (uuid/next)
        result  (await
                 (subscription-messages
                  team-id
                  (^:async fn [store _]
                    (ptk/emit! store
                               (dwntf/initialize team-id file-id)
                               #(assoc % :current-file-id file-id :current-page-id page-id)
                               (ptk/data-event ::dwpg/initialized page-id))
                    (await (async/settle)))))]
    (t/is (= [{:type :presence-update :file-id file-id :page-id page-id}]
             (filterv #(= :presence-update (:type %)) (:sent result))))))

;; Scenario: another session with its pointer on a page goes to another page
;; and comes back. Proves: its old pointer is not shown, and its version is
;; kept, as the page updates carry none.
(t/deftest a-session-back-on-a-page-shows-no-old-pointer
  (let [session-id (uuid/next)
        profile-id (uuid/next)
        page1      (uuid/next)
        page2      (uuid/next)
        presence   (fn [state message]
                     (ptk/update (dwntf/handle-presence (assoc message
                                                               :session-id session-id
                                                               :profile-id profile-id))
                                 state))
        pointer    (fn [state]
                     (ptk/update (dwntf/handle-pointer-update {:session-id session-id
                                                               :page-id page1
                                                               :position (gpt/point 10 20)})
                                 state))
        state      (-> {}
                       (presence {:type :presence :version "2.0" :page-id page1})
                       (pointer))
        _          (t/is (some? (get-in state [:workspace-presence session-id :point])))
        state      (-> state
                       (presence {:type :presence-update :page-id page2})
                       (presence {:type :presence-update :page-id page1}))
        session    (get-in state [:workspace-presence session-id])]
    (t/is (= page1 (:page-id session)))
    (t/is (nil? (:point session)) "no pointer until the session moves it")
    (t/is (= "2.0" (:version session)))))
