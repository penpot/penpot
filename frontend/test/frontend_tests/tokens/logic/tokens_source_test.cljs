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
   [app.main.data.helpers :as dsh]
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
