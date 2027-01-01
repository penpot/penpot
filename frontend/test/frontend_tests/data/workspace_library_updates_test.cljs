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
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.composable.core :as tm]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.types.file :as ctf]
   [app.common.types.text :as txt]
   [app.common.uuid :as uuid]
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

(defn- install-with-library
  ([changed?] (install-with-library changed? 0))
  ([changed? revn]
   (let [[library file] (library-and-file changed?)
         library        (assoc library :revn revn)]
     (ftm/install-situation (-> (tm/make-situation file)
                                (tm/with-aux-files {(:id library) library})))
     library)))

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

(defn- synced-library-ids
  "The libraries the server was told the file synced with, in order."
  []
  (->> @mock/rpc-calls
       (filter #(= :update-file-library-sync-status (:cmd %)))
       (mapv (comp :library-id :params))))

(defn- await-sync-status-sent
  "Wait for the request that tells the server the file synced with the
   library, which `sync-file` sends after a delay."
  ([] (await-sync-status-sent (cthi/id :library)))
  ([library-id]
   (await-until #(some #{library-id} (synced-library-ids)))))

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

(t/deftest ^:async sync-dialog-stays-open-after-updating-the-main-of-another-component
  (await
   (mock/with-mocks*
     {rp/cmd!   rpc-on-subscribe
      rx/timer  mock/timer-mock}
     (let [[library file] (library-and-file true)
           library        (ctho/add-simple-component library :other-c :other-main :other-main-child)
           file           (cthc/instantiate-component file :other-c :other-copy
                                                      :library library
                                                      :children-labels [:other-copy-child])]
       (ftm/install-situation (-> (tm/make-situation file)
                                  (tm/with-aux-files {(:id library) library})))
       (await (ftm/await-step [(dwl/notify-sync-file)] 1000 sync-dialog-shown?))
       (await (ftm/await-step [(dwl/update-component-sync (cthi/id :other-copy) (:id library))]))
       (t/is (sync-dialog-shown?))
       (t/is (= old-color (copy-fill)))
       (t/testing "accepting it applies the pending update"
         ((-> (notification) :accept :callback))
         (await (await-until #(= new-color (copy-fill))))
         (t/is (= new-color (copy-fill)))
         (t/is (not (sync-dialog-shown?)))
         (t/is (= :settled (await (await-sync-status-sent)))))))))

(defn- second-library-and-file
  "Another changed library, whose component :second-c has the copy
   :second-copy in the returned `file`."
  [file]
  (let [library (-> (cthf/sample-file :second-library :is-shared true)
                    (ctho/add-simple-component :second-c :second-main :second-main-child
                                               :child-params {:fills (cths/sample-fills-color
                                                                      :fill-color old-color)})
                    (ctf/update-file-data
                     #(assoc-in % [:components (cthi/id :second-c) :modified-at] component-changed-at))
                    (assoc :synced-at synced-at
                           :modified-at library-changed-at))
        file    (cthc/instantiate-component file :second-c :second-copy
                                            :library library
                                            :children-labels [:second-copy-child])]
    [(cths/update-shape library :second-main-child :fills (cths/sample-fills-color :fill-color new-color))
     file]))

(defn- second-copy-fill
  []
  (-> (cths/get-shape (ftm/current-file) :second-copy-child) :fills first :fill-color))

(defn- install-with-two-libraries
  "Install a file with copies of two changed libraries, and wait for the
   notice that offers both updates."
  []
  (let [[library file]        (library-and-file true)
        [second-library file] (second-library-and-file file)]
    (ftm/install-situation (-> (tm/make-situation file)
                               (tm/with-aux-files {(:id library)        library
                                                   (:id second-library) second-library})))
    (ftm/await-step [(dwl/notify-sync-file)] 1000 sync-dialog-shown?)))

(defn- update-library
  "Update a single library, as the updates tab of the libraries dialog does,
   and wait until the server knows."
  [label]
  (-> (ftm/await-step [(dwl/update-libraries (:id (ftm/current-file)) [(cthi/id label)])])
      (.then #(await-sync-status-sent (cthi/id label)))))

(t/deftest ^:async sync-dialog-stays-open-while-another-library-has-updates
  (await
   (mock/with-mocks*
     {rp/cmd!   rpc-on-subscribe
      rx/timer  mock/timer-mock}
     (t/is (= :settled (await (install-with-two-libraries))))
     (t/is (= :settled (await (update-library :library))))
     (t/is (= new-color (copy-fill)))
     (t/is (= old-color (second-copy-fill)))
     (t/is (sync-dialog-shown?))
     (t/testing "accepting it updates only the library left"
       ((-> (notification) :accept :callback))
       (t/is (= :settled (await (await-sync-status-sent (cthi/id :second-library)))))
       (t/is (= new-color (second-copy-fill)))
       (t/is (= [(cthi/id :library) (cthi/id :second-library)] (synced-library-ids)))
       (t/is (not (sync-dialog-shown?)))))))

(t/deftest ^:async sync-dialog-closes-once-each-library-is-updated-on-its-own
  (await
   (mock/with-mocks*
     {rp/cmd!   rpc-on-subscribe
      rx/timer  mock/timer-mock}
     (t/is (= :settled (await (install-with-two-libraries))))
     (t/is (= :settled (await (update-library :library))))
     (t/is (= :settled (await (update-library :second-library))))
     (t/is (= new-color (copy-fill)))
     (t/is (= new-color (second-copy-fill)))
     (t/is (not (sync-dialog-shown?))))))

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
       (ftm/install-situation (-> (tm/make-situation file)
                                  (tm/with-aux-files {(:id library) library})))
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
                :libraries (select-keys (:files @st/state) [(cthi/id :library)])})))

(defn- offers-library-update?
  []
  (str/includes? (render-updates) (str "data-library-id=\"" (cthi/id :library) "\"")))

(defn- library-fill
  [label color]
  (cths/sample-fill-color :fill-color color
                          :fill-color-ref-id (cthi/id label)
                          :fill-color-ref-file (cthi/id :library)))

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
