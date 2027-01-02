;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-library-updates-test
  "How a file learns that a linked library changed and offers to sync: the
   library change pushed by the server, the check of which libraries need a
   sync, the sync dialog and its update and dismiss actions, and the sync
   itself from an external library."
  (:require
   ["react-dom/server" :as rds]
   [app.common.data :as d]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.component-index :as cfci]
   [app.common.logic.libraries :as cll]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.file :as ctf]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.notifications :as dwn]
   [app.main.data.workspace.tokens.propagation :as dwtp]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.ui.workspace.libraries :as wlu]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [cuerdas.core :as str]
   [frontend-tests.composable-tests.interpreter :as ftm]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [potok.v2.core :as ptk]
   [rumext.v2 :as mf]))

(t/use-fixtures :each ftm/fixture)

(def ^:private old-color "#111111")
(def ^:private new-color "#222222")

(def ^:private synced-at (js/Date. 1000))
(def ^:private component-changed-at (js/Date. 2000))
(def ^:private library-changed-at (js/Date. 3000))

(defn- library-and-file
  "A library whose component :lib-c changed after the file last synced
   with it, and a file with a copy of :lib-c. With `changed?`, the main
   child got a fill after the copy was made, so a sync changes the copy."
  [changed?]
  (let [library (-> (cthf/sample-file :library :is-shared true)
                    (ctho/add-simple-component :lib-c :lib-main :lib-main-child
                                               :child-params {:fills (cths/sample-fills-color
                                                                      :fill-color old-color)})
                    ;; `ctkl/update-component` would stamp the current date
                    (ctf/update-file-data
                     #(assoc-in % [:components (cthi/id :lib-c) :modified-at] component-changed-at))
                    (assoc :synced-at synced-at
                           :modified-at library-changed-at))
        file    (-> (cthf/sample-file :file1)
                    (cthc/instantiate-component :lib-c :copy
                                                :library library
                                                :children-labels [:copy-child])
                    (ctho/add-rect :rect))]
    [(cond-> library
       changed?
       (cths/update-shape :lib-main-child :fills (cths/sample-fills-color :fill-color new-color)))
     file]))

(defn- install-linked-library
  [file library]
  (ftm/install-situation (-> (tm/make-situation file)
                             (tm/with-aux-files {(:id library) library})))
  (st/emit! #(assoc-in % [:files (:id library) :library-link-id] [(:workspace-load-id %) (uuid/next)])))

(defn- install-with-library
  ([changed?] (install-with-library changed? 0))
  ([changed? revn]
   (let [[library file] (library-and-file changed?)
         library        (assoc library :revn revn)]
     (install-linked-library file library)
     library)))

(defn- install-marked-library
  [library file]
  (install-linked-library file (assoc library :deleted-at (js/Date. 5000)))
  library)

(defn- current-library
  []
  (get-in @st/state [:files (cthi/id :library)]))

(defn- mark-current-library
  []
  (st/emit! #(assoc-in % [:files (cthi/id :library) :deleted-at] (js/Date. 5000))))

(defn- color-fill
  [label color library-label]
  (cths/sample-fill-color :fill-color color
                          :fill-color-ref-id (cthi/id label)
                          :fill-color-ref-file (cthi/id library-label)))

(defn- live-library
  []
  (get-in @st/state [:files (cthi/id :library)]))

(defn- copy-fill
  []
  (-> (cths/get-shape (ftm/current-file) :copy-child) :fills first :fill-color))

(defn- sleep
  [ms]
  (js/Promise. (fn [resolve] (js/setTimeout resolve ms))))

(defn- await-until
  "Wait up to a second for `ready?`."
  [ready?]
  (ftm/await-step [] 1000 ready?))

(defn- notification
  []
  (:notification @st/state))

(defn- rpc-commands
  []
  (set (map :cmd @mock/rpc-calls)))

(def ^:private rpc-on-subscribe
  ;; An `rp/cmd!` double that records a call when its stream is subscribed,
  ;; as the real one sends the request only then.
  (mock/stub
   (fn [cmd params & _]
     (rx/defer (fn []
                 (swap! mock/rpc-calls conj {:cmd cmd :params params})
                 (rx/of nil))))))

(defn- await-sync-status-sent
  "Wait for the request that tells the server the file synced with the
   library, which `sync-file` sends after a delay."
  []
  (await-until #(contains? (rpc-commands) :update-file-library-sync-status)))

;; ----- Which libraries need a sync

(t/deftest assets-need-sync
  (let [[library file] (library-and-file true)
        data           (:data file)]
    (t/testing "a library changed after the last sync, with a used component changed too"
      (t/is (= [{:shape-id (cthi/id :copy) :asset-id (cthi/id :lib-c)
                 :asset-type :component :container-id (cthf/current-page-id file)}]
               (vec (dwl/assets-need-sync library data)))))
    (t/testing "the file itself"
      (t/is (nil? (dwl/assets-need-sync library (assoc data :id (:id library))))))
    (t/testing "a library not changed since the last sync"
      (t/is (nil? (dwl/assets-need-sync (assoc library :synced-at (js/Date. 4000)) data))))
    (t/testing "changes before the date the user dismissed the updates"
      (t/is (nil? (dwl/assets-need-sync library data (js/Date. 4000)))))
    (t/testing "a used component that did not change"
      (t/is (empty? (dwl/assets-need-sync (assoc library :synced-at (js/Date. 2500)) data))))))

;; ----- The sync dialog

(defn- sync-dialog-shown?
  []
  (= :sync-dialog (:tag (notification))))

(t/deftest ^:async sync-dialog-updates-the-copies
  (await
   (mock/with-mocks*
     {rp/cmd!   rpc-on-subscribe
      rx/timer  mock/timer-mock}
     (install-with-library true)
     (t/is (= :settled (await (ftm/await-step [(dwl/notify-sync-file)] 1000 sync-dialog-shown?))))
     ((-> (notification) :accept :callback))
     (await (await-until #(= new-color (copy-fill))))
     (t/is (= new-color (copy-fill)))
     (t/is (not= :visible (:status (notification))))
     (t/is (some? (:synced-at (live-library))))
     (t/is (not= synced-at (:synced-at (live-library))))
     (t/is (= :settled (await (await-sync-status-sent)))))))

(t/deftest ^:async updating-a-library-propagates-the-file-tokens
  ;; the update of the sync dialog and of the libraries dialog's updates tab
  (await
   (mock/with-mocks*
     {rp/cmd!   rpc-on-subscribe
      rx/timer  mock/timer-mock}
     (install-with-library true)
     (let [events (atom [])
           sub    (rx/sub! (->> st/stream
                                (rx/map ptk/type)
                                (rx/filter #{::dwl/sync-file ::dwtp/propagate-workspace-tokens}))
                           #(swap! events conj %))]
       (t/is (= :settled (await (ftm/await-step [(dwl/update-libraries (:id (ftm/current-file))
                                                                       [(:id (live-library))])]))))
       (await (await-until #(= new-color (copy-fill))))
       (rx/dispose! sub)
       (t/is (= [::dwl/sync-file ::dwtp/propagate-workspace-tokens] @events))))))

(t/deftest ^:async sync-dialog-dismiss-ignores-the-changes
  (await
   (mock/with-mocks*
     {rp/cmd! mock/rpc-cmd-mock}
     (install-with-library true)
     (await (ftm/await-step [(dwl/notify-sync-file)] 1000 sync-dialog-shown?))
     ((-> (notification) :cancel :callback))
     (t/is (some? (:ignore-sync-until (ftm/current-file))))
     (t/is (contains? (rpc-commands) :ignore-file-library-sync-status))
     (t/is (= old-color (copy-fill)))
     (t/testing "no dialog for the same changes afterwards"
       (st/emit! (dwl/notify-sync-file))
       (await (sleep 50))
       (t/is (not (sync-dialog-shown?)))))))

(t/deftest ^:async no-sync-dialog-when-the-sync-changes-nothing
  (install-with-library false)
  (st/emit! (dwl/notify-sync-file))
  (await (sleep 50))
  (t/is (not (sync-dialog-shown?))))

(defn- view-only
  []
  (ptk/reify ::view-only
    ptk/UpdateEvent
    (update [_ state]
      (assoc-in state [:permissions :can-edit] false))))

(t/deftest ^:async no-sync-dialog-without-edit-permission
  (install-with-library true)
  (st/emit! (view-only) (dwl/notify-sync-file))
  (await (sleep 50))
  (t/is (not (sync-dialog-shown?))))

;; ----- Changes pushed by the server

(defn- rename-change
  [library]
  {:type :mod-obj
   :page-id (cthf/current-page-id library)
   :id (cthi/id :lib-main-child)
   :operations [{:type :set :attr :name :val "Renamed"}]})

(t/deftest ^:async library-change-from-the-server
  (await
   (mock/with-mocks*
     {dwl/fetch-library-thumbnails (mock/stub (fn [_] (ptk/data-event ::no-thumbnails)))}
     (let [library (install-with-library true 6)
           message {:type :library-change
                    :library-change true
                    :profile-id (uuid/next)
                    :session-id (uuid/next)
                    :file-id (:id library)
                    :vern (:vern library)
                    :revn 7
                    :modified-at (js/Date. 5000)
                    :changes [(rename-change library)]}]
       (t/is (= :settled (await (ftm/await-step [(dwn/handle-library-change message)]))))
       (let [library' (live-library)]
         (t/is (= 7 (:revn library')))
         (t/is (= (js/Date. 5000) (:modified-at library')))
         (t/is (= "Renamed" (:name (cths/get-shape library' :lib-main-child)))))))))

(defn- no-thumbnails
  [_]
  (ptk/reify ::no-thumbnails
    ptk/WatchEvent
    (watch [_ _ _] (rx/empty))))

(t/deftest ^:async restoring-a-linked-library-offers-to-sync-older-content
  (let [read (rx/subject)]
    (await
     (mock/with-mocks*
       {dwl/fetch-library-thumbnails (mock/stub no-thumbnails)
        rp/cmd! (mock/stub
                 (fn [cmd params & args]
                   (if (= :get-file cmd)
                     (rx/observe-on :async read)
                     (apply rpc-on-subscribe cmd params args))))
        rx/timer mock/timer-mock}
       (let [library (install-with-library false 6)
             team-id (uuid/next)
             restored (-> library
                          (cths/update-shape :lib-main-child :fills (cths/sample-fills-color
                                                                     :fill-color new-color))
                          (assoc :revn 7 :vern 1 :modified-at (js/Date. 900))
                          (assoc-in [:data :components (cthi/id :lib-c) :modified-at] (js/Date. 800)))]
         (st/emit! #(assoc % :current-team-id team-id)
                   (dwn/handle-library-restored {:type :library-restored :topic team-id
                                                 :file-id (:id library) :revn 7 :vern 1}))
         (rx/push! read restored)
         (await (await-until #(= 1 (:vern (live-library)))))
         (t/is (= 1 (:vern (live-library))))
         (t/is (= old-color (copy-fill)) "restore does not synchronize copies without asking")
         (t/is (= :settled (await (await-until sync-dialog-shown?))))
         (let [copy-id   (cthi/id :lib-c)
               get-offer #(dwl/get-library-sync-assets (:files @st/state) (:data (ftm/current-file))
                                                       (live-library) nil)]
           (t/is (= [[:component copy-id]] (mapv (juxt :asset-type :asset-id) (get-offer)))
                 "Updates lists the affected component despite its historical date")
           (when-let [accept (get-in (notification) [:accept :callback])]
             (accept))
           (t/is (= :settled (await (await-sync-status-sent))))
           (t/is (= new-color (copy-fill)))
           (t/is (empty? (get-offer)) "syncing the restored content clears the offer")))))))

(defn- ^:async with-restored-assets
  [file library restored run]
  (let [team-id  (uuid/next)
        library  (assoc library :revn 6 :synced-at synced-at :modified-at library-changed-at)
        restored (assoc restored :revn 7 :vern 1 :modified-at (js/Date. 900))]
    (await
     (mock/with-mocks*
       {dwl/fetch-library-thumbnails (mock/stub no-thumbnails)
        rp/cmd! (mock/stub (fn [cmd params & args]
                             (if (= :get-file cmd)
                               (rx/observe-on :async (rx/of restored))
                               (apply rpc-on-subscribe cmd params args))))
        rx/timer mock/timer-mock}
       (install-linked-library file library)
       (st/emit! #(assoc % :current-team-id team-id)
                 (dwn/handle-library-restored {:type :library-restored :topic team-id
                                               :file-id (:id library) :revn 7 :vern 1}))
       (t/is (= :settled (await (await-until #(= 1 (:vern (live-library)))))))
       (await (run))))))

(defn- render-updates
  []
  (rds/renderToStaticMarkup
   (mf/element @#'wlu/updates-tab*
               {:file-id (:id (ftm/current-file))
                :files (:files @st/state)
                :libraries (dissoc (:files @st/state) (:current-file-id @st/state))})))

(defn- offers-library-update?
  []
  (str/includes? (render-updates) (str "data-library-id=\"" (cthi/id :library) "\"")))

(defn- library-fill
  [label color]
  (cths/sample-fill-color :fill-color color
                          :fill-color-ref-id (cthi/id label)
                          :fill-color-ref-file (cthi/id :library)))

(defn- ^:async check-indirect-update
  [scenario]
  (let [[library file] (library-and-file true)
        indirect (-> library
                     (dissoc :synced-at)
                     (cths/add-sample-library-color :swatch :color new-color)
                     (cond-> (= scenario :deleted-color)
                       (update-in [:data :colors] dissoc (cthi/id :swatch))))
        direct   (-> (cthf/sample-file :direct :is-shared true)
                     (cths/add-sample-library-color :direct-color :color new-color)
                     (assoc-in [:data :colors (cthi/id :direct-color) :modified-at] component-changed-at)
                     (assoc :modified-at library-changed-at))
        fill     (library-fill :swatch old-color)
        file     (-> file
                     (cths/update-shape :rect :fills [fill])
                     (ctho/add-rect :other :fills [(color-fill :direct-color old-color :direct)]))
        id       (:id indirect)
        lists    (atom 0)
        delay    rx/delay
        missing? (= scenario :failed-refresh)
        get-fill #(-> (cths/get-shape (ftm/current-file) %) :fills first)]
    (await
     (mock/with-mocks*
       {rx/timer mock/timer-mock
        rx/delay (mock/stub (fn [ms source] (if (= ms 1000) source (delay ms source))))
        rp/cmd! (mock/stub
                 (fn [cmd params]
                   (->> (case cmd
                          :get-file-libraries
                          (if (= 1 (swap! lists inc))
                            (rx/of [{:id (:id direct) :modified-at library-changed-at :is-indirect false}
                                    {:id id :modified-at library-changed-at :is-indirect true}])
                            (rx/throw (ex-info "Refresh failed" {:type :network})))
                          :get-file
                          (cond
                            (= (:id params) (:id direct)) (rx/of direct)
                            missing? (rx/throw (ex-info "Unavailable" {:type :not-found}))
                            :else (rx/of indirect))
                          :get-file-object-thumbnails (rx/of {})
                          (rpc-on-subscribe cmd params))
                        (rx/observe-on :async))))}
       (ftm/install-situation (tm/make-situation file))
       (st/emit! (#'dw/fetch-libraries (:id file) #{}))
       (await (async/wait-for sync-dialog-shown? "the direct library offers an update"))
       (t/is (= (if missing? 2 1) @lists))
       (t/is (:is-indirect (current-library)))
       (t/is (= missing? (nil? (:data (current-library)))))
       (when-not missing?
         (t/is (offers-library-update?)))
       (t/is (str/includes? (render-updates) (str "data-library-id=\"" (:id direct) "\"")))
       (let [accept (get-in (notification) [:accept :callback])]
         (case scenario
           :lost-data (st/emit! #(update-in % [:files id] dissoc :data))
           :old-opening (st/emit! #(assoc-in % [:files id :library-link-id] [(uuid/next) (uuid/next)]))
           nil)
         (when-not (= scenario :deleted-color)
           (t/is (not (offers-library-update?)))
           (let [only-indirect (update @st/state :files dissoc (:id direct))
                 notices       (atom [])]
             (await (async/observe (ptk/watch (dwl/notify-sync-file) only-indirect (rx/empty))
                                   :on-next #(swap! notices conj %)))
             (t/is (empty? @notices))))
         (when (nil? (:data (current-library)))
           (t/is (empty? (dwl/get-library-sync-assets (:files @st/state) (:data file) (current-library) nil))))
         (accept))
       (t/is (= :settled (await (ftm/await-step []))))
       (await (async/wait-for #(contains? (rpc-commands) :update-file-library-sync-status) "sync recorded"))
       (await (async/settle))
       (t/is (= new-color (:fill-color (get-fill :other))))
       (t/is (= id (:component-file (cths/get-shape (ftm/current-file) :copy))))
       (if (= scenario :deleted-color)
         (do
           (t/is (= new-color (copy-fill)))
           (t/is (= (dissoc fill :fill-color-ref-file :fill-color-ref-id) (get-fill :rect)))
           (t/is (some? (:synced-at (current-library)))))
         (do
           (t/is (= old-color (copy-fill)))
           (t/is (= fill (get-fill :rect)))
           (t/is (nil? (:synced-at (current-library))))
           (t/is (= [(:id direct)]
                    (keep #(get-in % [:params :library-id]) @mock/rpc-calls)))))))))

(t/deftest ^:async failed-indirect-read-and-refresh-do-not-detach-assets
  (await (check-indirect-update :failed-refresh)))

(t/deftest ^:async accepting-updates-skips-a-library-that-lost-its-data
  (await (check-indirect-update :lost-data)))

(t/deftest ^:async accepting-updates-skips-data-from-another-opening
  (await (check-indirect-update :old-opening)))

(t/deftest ^:async a-loaded-indirect-library-can-detach-a-deleted-color
  (await (check-indirect-update :deleted-color)))

(t/deftest ^:async a-selection-from-another-consumer-cannot-sync-a-shared-library
  (let [library (install-with-library true)
        event   (dwl/update-libraries (uuid/next) [(:id library)])
        events  (atom [])]
    (await (async/observe (ptk/watch event @st/state (rx/empty))
                          :on-next #(swap! events conj (ptk/type %))))
    (t/is (not-any? #{::dwl/sync-file ::dwtp/propagate-workspace-tokens} @events))))

(t/deftest ^:async updates-releases-the-button-when-the-only-library-lost-its-data
  (let [library (install-with-library true)
        id      (:id library)
        events  (atom [])
        sub     (rx/sub! (->> st/stream
                              (rx/map ptk/type)
                              (rx/filter #{::dwl/sync-file ::dwtp/propagate-workspace-tokens}))
                         #(swap! events conj %))]
    (try
      (t/is (= :settled (await (ftm/await-step [#(update-in % [:files id] dissoc :data)
                                                (dwl/set-updating-library true)
                                                (dwl/update-libraries (:id (ftm/current-file)) [id])]))))
      (t/is (not (:updating-library @st/state)))
      (t/is (empty? @events))
      (t/is (= synced-at (:synced-at (current-library))))
      (finally (rx/dispose! sub)))))

(t/deftest ^:async a-missing-color-alone-makes-the-library-updatable-after-restore
  (let [library  (-> (cthf/sample-file :library :is-shared true)
                     (cths/add-sample-library-color :missing-color :color old-color))
        fill     (library-fill :missing-color old-color)
        file     (-> (cthf/sample-file :file1)
                     (ctho/add-rect :rect :fills [fill]))
        restored (update-in library [:data :colors] dissoc (cthi/id :missing-color))
        get-fill #(-> (cths/get-shape (ftm/current-file) :rect) :fills first)]
    (await
     (with-restored-assets
       file library restored
       (^:async fn []
         (t/is (= fill (get-fill)) "restore leaves the reference in place until the user updates")
         (t/is (offers-library-update?) "the library row offers Update with no surviving asset")
         (t/is (= :settled (await (await-until sync-dialog-shown?))))
         (await (ftm/await-step [(dwl/update-libraries (:id file) [(:id library)])]))
         (t/is (= :settled (await (await-sync-status-sent))))
         (t/is (= (dissoc fill :fill-color-ref-id :fill-color-ref-file) (get-fill)))
         (t/is (not (offers-library-update?))))))))

(t/deftest ^:async updates-lists-only-the-changed-color-on-a-shape-with-two-colors
  (let [library  (-> (cthf/sample-file :library :is-shared true)
                     (cths/add-sample-library-color :changed-color :name "Changed swatch" :color old-color)
                     (cths/add-sample-library-color :same-color :name "Unchanged swatch" :color old-color))
        changed  (library-fill :changed-color old-color)
        same     (library-fill :same-color old-color)
        file     (-> (cthf/sample-file :file1)
                     (ctho/add-rect :rect :fills [changed same]))
        restored (-> library
                     (update-in [:data :colors (cthi/id :changed-color)]
                                assoc :color new-color :modified-at (js/Date. 800))
                     (assoc-in [:data :colors (cthi/id :same-color) :modified-at] (js/Date. 800)))
        fills    #(-> (cths/get-shape (ftm/current-file) :rect) :fills)]
    (await
     (with-restored-assets
       file library restored
       (^:async fn []
         (t/is (= :settled (await (await-until sync-dialog-shown?))))
         (let [markup (render-updates)]
           (t/is (str/includes? markup "Changed swatch"))
           (t/is (not (str/includes? markup "Unchanged swatch"))))
         (t/is (= [changed same] (vec (fills))))
         (await (ftm/await-step [(dwl/update-libraries (:id file) [(:id library)])]))
         (t/is (= :settled (await (await-sync-status-sent))))
         (t/is (= [(assoc changed :fill-color new-color) same] (vec (fills)))))))))

(t/deftest ^:async a-missing-typography-alone-makes-the-library-updatable-after-restore
  (let [library  (-> (cthf/sample-file :library :is-shared true)
                     (cths/add-sample-typography :missing-style :font-size "24"))
        file     (-> (cthf/sample-file :file1)
                     (ctho/add-text :text "A"))
        content  (txt/transform-nodes
                  txt/is-text-node?
                  #(assoc % :font-size "24"
                          :typography-ref-id (cthi/id :missing-style)
                          :typography-ref-file (:id library))
                  (:content (cths/get-shape file :text)))
        file     (cths/update-shape file :text :content content)
        restored (update-in library [:data :typographies] dissoc (cthi/id :missing-style))
        get-span #(->> (:content (cths/get-shape (ftm/current-file) :text))
                       (txt/node-seq txt/is-text-node?)
                       first)]
    (await
     (with-restored-assets
       file library restored
       (^:async fn []
         (t/is (= (cthi/id :missing-style) (:typography-ref-id (get-span))))
         (t/is (offers-library-update?))
         (t/is (= :settled (await (await-until sync-dialog-shown?))))
         (await (ftm/await-step [(dwl/update-libraries (:id file) [(:id library)])]))
         (t/is (= :settled (await (await-sync-status-sent))))
         (t/is (= "24" (:font-size (get-span))))
         (t/is (not (contains? (get-span) :typography-ref-id)))
         (t/is (not (contains? (get-span) :typography-ref-file)))
         (t/is (not (offers-library-update?))))))))

(t/deftest ^:async restoring-a-color-that-already-matches-does-not-offer-an-update
  (let [library (-> (cthf/sample-file :library :is-shared true)
                    (cths/add-sample-library-color :same-color :color old-color))
        file    (-> (cthf/sample-file :file1)
                    (ctho/add-rect :rect :fills [(library-fill :same-color old-color)]))]
    (await
     (with-restored-assets
       file library library
       (^:async fn []
         (await (async/settle))
         (t/is (not (offers-library-update?)))
         (t/is (not (sync-dialog-shown?))))))))

;; ----- Sync from an external library

(t/deftest ^:async sync-from-an-external-library
  (await
   (mock/with-mocks*
     {rp/cmd!   rpc-on-subscribe
      rx/timer  mock/timer-mock}
     (let [library (install-with-library true)]
       (await (ftm/await-step [(dwl/set-updating-library true)
                               (dwl/sync-file (:id (ftm/current-file)) (:id library))]))
       (t/is (= new-color (copy-fill)))
       (t/is (not (:updating-library @st/state)))
       (t/is (some? (:synced-at (live-library))))
       (t/is (not= synced-at (:synced-at (live-library))))
       (t/is (= :settled (await (await-sync-status-sent))))))))

(t/deftest ^:async set-updating-library
  (await (ftm/await-step [(dwl/set-updating-library true)]))
  (t/is (true? (:updating-library @st/state)))
  (await (ftm/await-step [(dwl/set-updating-library false)]))
  (t/is (nil? (:updating-library @st/state))))

(defn- marked-color-library
  [& color-specs]
  (let [library (cthf/sample-file :library :is-shared true)]
    (-> (reduce (fn [library [label name color modified-at]]
                  (-> library
                      (cths/add-sample-library-color label :name name :color color)
                      (assoc-in [:data :colors (cthi/id label) :modified-at] modified-at)))
                library
                color-specs)
        (assoc :synced-at synced-at :modified-at (js/Date. 3000)))))

(defn- marked-file-with-fills
  [fills]
  (-> (cthf/sample-file :file1)
      (ctho/add-rect :rect :fills fills)))

(t/deftest ^:async updates-offers-only-effective-recent-colors-of-a-marked-library
  (let [library (marked-color-library
                 [:same-color "Unchanged swatch" old-color (js/Date. 2000)]
                 [:changed-color "Changed swatch" new-color (js/Date. 2000)])
        file    (marked-file-with-fills
                 [(color-fill :same-color old-color :library)
                  (color-fill :changed-color old-color :library)])]
    (install-marked-library library file)
    (await (async/settle))
    (let [markup (render-updates)]
      (t/is (offers-library-update?))
      (t/is (str/includes? markup "Changed swatch"))
      (t/is (not (str/includes? markup "Unchanged swatch"))))))

(t/deftest ^:async updates-offers-the-same-color-once-when-any-use-differs
  (let [library (marked-color-library
                 [:shared-color "Shared swatch" new-color (js/Date. 2000)])
        file    (-> (cthf/sample-file :file1)
                    (ctho/add-rect :first :fills [(color-fill :shared-color new-color :library)])
                    (ctho/add-rect :second :fills [(color-fill :shared-color old-color :library)]))]
    (install-marked-library library file)
    (await (async/settle))
    (let [markup (render-updates)]
      (t/is (offers-library-update?))
      (t/is (= 1 (count (re-seq (re-pattern "Shared swatch") markup)))))))

(defn- marked-file-with-typography
  [library matching?]
  (let [typography (get-in library [:data :typographies (cthi/id :style)])
        file       (-> (cthf/sample-file :file1)
                       (ctho/add-text :text "A"))]
    (cths/update-shape
     file :text :content
     (txt/transform-nodes
      txt/is-text-node?
      #(cond-> (merge % (when matching?
                          (select-keys typography txt/typography-fields)))
         true (assoc :typography-ref-id (cthi/id :style)
                     :typography-ref-file (cthi/id :library))
         (not matching?) (assoc :font-size "12"))
      (:content (cths/get-shape file :text))))))

(defn- marked-typography-library
  []
  (-> (cthf/sample-file :library :is-shared true)
      (cths/add-sample-typography :style :name "Style" :font-family "Work Sans" :font-size "24")
      (assoc-in [:data :typographies (cthi/id :style) :modified-at] (js/Date. 2000))
      (assoc :synced-at synced-at :modified-at (js/Date. 3000))))

(t/deftest ^:async updates-offers-a-changed-typography-of-a-marked-library
  (let [library (marked-typography-library)
        file    (marked-file-with-typography library false)]
    (install-marked-library library file)
    (await (async/settle))
    (t/is (offers-library-update?))))

(t/deftest ^:async updates-skips-a-matching-typography-of-a-marked-library
  (let [library (marked-typography-library)
        file    (marked-file-with-typography library true)]
    (install-marked-library library file)
    (await (async/settle))
    (t/is (not (offers-library-update?)))))

(defn- get-marked-offers
  [library file expected-indexes expected-components]
  (let [library    (assoc library :deleted-at (js/Date. 5000))
        indexes    (atom 0)
        components (atom [])
        scans      (atom 0)
        build      cfci/build-index
        generate   cll/generate-sync-component-changes
        scan       cll/generate-sync-file-changes
        offers     (with-redefs [cfci/build-index
                                 (fn [data]
                                   (swap! indexes inc)
                                   (build data))
                                 cll/generate-sync-component-changes
                                 (fn [index fid cid lid libraries current]
                                   (swap! components conj cid)
                                   (generate index fid cid lid libraries current))
                                 cll/generate-sync-file-changes
                                 (fn
                                   ([changes group type fid id lid libs current]
                                    (swap! scans inc)
                                    (scan changes group type fid id lid libs current false))
                                   ([changes group type fid id lid libs current early?]
                                    (swap! scans inc)
                                    (scan changes group type fid id lid libs current early?)))]
                     (vec (dwl/get-library-sync-assets {(:id library) library} (:data file) library nil)))]
    (t/is (= expected-indexes @indexes))
    (t/is (= expected-components (count @components) (count (set @components))))
    (t/is (zero? @scans))
    offers))

(defn- get-full-scan-offers
  [library file]
  (let [fid       (:id file)
        lid       (:id library)
        libraries {fid file lid library}]
    (into []
          (comp (d/distinct-xf (juxt :asset-type :asset-id))
                (filter (fn [{:keys [asset-id]}]
                          (seq (:redo-changes
                                (cll/generate-sync-file-changes
                                 (pcb/empty-changes) nil :components fid asset-id lid libraries fid true))))))
          (dwl/assets-need-sync library (:data file)))))

(t/deftest marked-components-share-one-index-and-keep-first-use-order
  (let [ids     (range 64)
        label   #(keyword (str %1 %2))
        library (reduce (fn [lib i]
                          (-> lib
                              (ctho/add-minimal-component (label "component" i) (label "main" i))
                              (assoc-in [:data :components (cthi/id (label "component" i)) :modified-at]
                                        component-changed-at)))
                        (assoc (cthf/sample-file :library :is-shared true)
                               :synced-at synced-at :modified-at library-changed-at)
                        ids)
        file    (reduce (fn [file i]
                          (-> file
                              (cthc/instantiate-component (label "component" i) (label "copy" i) :library library)
                              (cthc/instantiate-component (label "component" i) (label "other" i) :library library)))
                        (cthf/sample-file :file1)
                        ids)
        changed (reduce #(cths/update-shape %1 (label "main" %2) :opacity 0.5) library (filter even? ids))
        offers  (get-marked-offers changed file 1 64)]
    (t/is (= 128 (count (dwl/assets-need-sync changed (:data file)))))
    (t/is (= 32 (count offers)))
    (t/is (= (get-full-scan-offers changed file) offers))))

(t/deftest marked-component-check-includes-nested-copies-in-deleted-mains
  (let [[library file] (library-and-file false)
        file           (cths/update-shape file :copy-child :fills (cths/sample-fills-color :fill-color "#333333"))
        nested         (-> file
                           (ctho/add-frame :outer)
                           (cthc/instantiate-component :lib-c :nested :parent-label :outer :library library)
                           (cthc/make-component :outer-c :outer))
        deleted        (ctho/delete-shape nested :outer)
        changed        (cths/update-shape library :lib-main-child :fills (cths/sample-fills-color :fill-color new-color))
        stored-offers  (get-full-scan-offers changed deleted)]
    (t/is (= [] (get-full-scan-offers changed file) (get-marked-offers changed file 1 1))
          "the visible copy overrides the fill")
    (t/is (= (get-full-scan-offers changed nested) (get-marked-offers changed nested 1 1)))
    (t/is (seq (get-in deleted [:data :components (cthi/id :outer-c) :objects])))
    (t/is (= [(cthi/id :copy)] (mapv :shape-id stored-offers)))
    (t/is (= stored-offers (get-marked-offers changed deleted 1 1)))))

(t/deftest marked-library-without-candidates-skips-the-index
  (let [[library file] (library-and-file true)]
    (t/is (empty? (get-marked-offers (assoc library :synced-at library-changed-at) file 0 0)))))

(t/deftest marked-color-alone-skips-the-index
  (let [library (marked-color-library [:color "Color" new-color component-changed-at])
        file    (marked-file-with-fills [(library-fill :color old-color)])]
    (t/is (= [:color] (mapv :asset-type (get-marked-offers library file 0 0))))))

(t/deftest marked-typography-alone-skips-the-index
  (let [library (marked-typography-library)
        file    (marked-file-with-typography library false)]
    (t/is (= [:typography] (mapv :asset-type (get-marked-offers library file 0 0))))))

(t/deftest ^:async updates-offers-a-changed-component-of-a-marked-library
  (let [[library file] (library-and-file true)]
    (install-marked-library library file)
    (await (async/settle))
    (t/is (offers-library-update?))
    (await
     (mock/with-mocks*
       {rp/cmd! rpc-on-subscribe
        rx/timer mock/timer-mock}
       (await (ftm/await-step [(dwl/update-libraries (:id file) [(:id library)])]))
       (t/is (= :settled (await (await-until #(= new-color (copy-fill))))))
       (t/is (empty? (get-marked-offers library (ftm/current-file) 1 1))
             "the old server sync date does not bring back the applied change")))))

(t/deftest ^:async updates-skips-an-unchanged-component-of-a-marked-library
  (let [[library file] (library-and-file false)]
    (install-marked-library library file)
    (await (async/settle))
    (t/is (not (offers-library-update?)))
    (await
     (mock/with-mocks*
       {rp/cmd! mock/rpc-cmd-mock
        rx/timer mock/timer-mock}
       (st/emit! (dwl/notify-sync-file))
       (await (async/settle))
       (t/is (not (sync-dialog-shown?)))))))

(t/deftest ^:async updates-skips-outdated-and-matching-recent-assets-of-a-marked-library
  (let [library (marked-color-library
                 [:old-color "Old swatch" new-color (js/Date. 500)]
                 [:recent-color "Matching swatch" old-color (js/Date. 2000)])
        file    (marked-file-with-fills
                 [(color-fill :old-color old-color :library)
                  (color-fill :recent-color old-color :library)])]
    (install-marked-library library file)
    (await (async/settle))
    (t/is (not (offers-library-update?)))
    (await
     (mock/with-mocks*
       {rp/cmd! mock/rpc-cmd-mock
        rx/timer mock/timer-mock}
       (st/emit! (dwl/notify-sync-file))
       (await (async/settle))
       (t/is (not (sync-dialog-shown?)))))))

(t/deftest ^:async dismissing-a-marked-library-notice-keeps-updates-available
  (let [library (marked-color-library
                 [:changed-color "Changed swatch" new-color (js/Date. 2000)])
        file    (marked-file-with-fills [(color-fill :changed-color old-color :library)])]
    (install-marked-library library file)
    (await (async/settle))
    (await
     (mock/with-mocks*
       {rp/cmd! mock/rpc-cmd-mock
        rx/timer mock/timer-mock}
       (t/is (offers-library-update?))
       (st/emit! (dwl/notify-sync-file))
       (t/is (= :settled (await (await-until sync-dialog-shown?))))
       ((-> (notification) :cancel :callback))
       (await (await-until #(some? (:ignore-sync-until (ftm/current-file)))))
       (await (async/settle))
       (t/is (not (sync-dialog-shown?)))
       (t/is (offers-library-update?) "dismissing the notice keeps the Update action")
       (st/emit! (dwl/notify-sync-file))
       (await (async/settle))
       (t/is (not (sync-dialog-shown?)))))))

(t/deftest ^:async applying-a-marked-library-change-and-reopening-does-not-offer-it-again
  (let [library (marked-color-library
                 [:changed-color "Changed swatch" new-color (js/Date. 2000)])
        file    (marked-file-with-fills [(color-fill :changed-color old-color :library)])
        lib-id  (cthi/id :library)
        file-id (cthi/id :file1)]
    (install-marked-library library file)
    (await (async/settle))
    (t/is (offers-library-update?))
    (let [shape-fill #(-> (cths/get-shape (ftm/current-file) :rect) :fills first :fill-color)]
      (await
       (mock/with-mocks*
         {rp/cmd! rpc-on-subscribe
          rx/timer mock/timer-mock}
         (await (ftm/await-step [(dwl/update-libraries file-id [lib-id])]))
         (t/is (= :settled (await (await-until #(= new-color (shape-fill))))))
         (t/is (= new-color (shape-fill)))))
      (let [load-id (uuid/next)]
        (st/emit! #(-> %
                       (assoc-in [:files lib-id :synced-at] synced-at)
                       (update-in [:files lib-id] dissoc ::dps/restored-library-at)
                       (assoc :workspace-load-id load-id)
                       (assoc-in [:files lib-id :library-link-id] [load-id (uuid/next)]))))
      (await (async/settle))
      (t/is (not (offers-library-update?)))
      (await
       (mock/with-mocks*
         {rp/cmd! mock/rpc-cmd-mock
          rx/timer mock/timer-mock}
         (st/emit! (dwl/notify-sync-file))
         (await (async/settle))
         (t/is (not (sync-dialog-shown?)))
         (st/emit! #(-> %
                        (assoc-in [:files lib-id :data :colors (cthi/id :changed-color) :color] "#333333")
                        (assoc-in [:files lib-id :data :colors (cthi/id :changed-color) :modified-at]
                                  (js/Date. 4000))))
         (await (async/settle))
         (t/is (offers-library-update?))
         (st/emit! (dwl/notify-sync-file))
         (t/is (= :settled (await (await-until sync-dialog-shown?)))))))))
