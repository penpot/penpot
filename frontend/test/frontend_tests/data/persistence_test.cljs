;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.persistence-test
  "Tests for the file persistence save pipeline (`app.main.data.persistence`):
  read-only saves, the stalled-save watchdog, the core save pipeline
  (queueing, failures, recovery), and the transient/terminal failure
  classification. Retry-episode behavior lives in
  `frontend-tests.data.persistence-retry-test`, the rollback of a partly
  rejected save in `frontend-tests.data.persistence-rollback-test`.

  The watchdog and read-only tests are fully async: `mock/with-mocks*`
  installs the doubles, `^:async` bodies `await` observable effects (never
  assert straight after a trigger), and completion propagates through
  promises — test code threads no `done`. The remaining tests still use
  `mock/with-mocks` with an explicit `done` chain."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.files.changes-builder :as pcb]
   [app.common.files.changes-json :as changes-json]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-replay :as replay]
   [app.common.files.tokens :as cfo]
   [app.common.geom.rect :as grc]
   [app.common.json :as json]
   [app.common.logic.tokens :as clo]
   [app.common.test-helpers.components :as cthc]
   [app.common.test-helpers.compositions :as ctho]
   [app.common.test-helpers.files :as cthf]
   [app.common.test-helpers.ids-map :as cthi]
   [app.common.test-helpers.shapes :as cths]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.types.shape :as cts]
   [app.common.types.tokens-lib :as tokens]
   [app.common.types.typography :as typography]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.auth :as da]
   [app.main.data.changes :as dch]
   [app.main.data.comments :as dcmt]
   [app.main.data.common :as dc]
   [app.main.data.event :as ev]
   [app.main.data.fonts :as df]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.commits :as pcm]
   [app.main.data.persistence.order :as order]
   [app.main.data.render-wasm :as drw]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.common :as dwc]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.notifications :as dwn]
   [app.main.data.workspace.pages :as dwp]
   [app.main.data.workspace.shapes :as dwsh]
   [app.main.data.workspace.undo :as dwu]
   [app.main.errors :as errors]
   [app.main.features :as features]
   [app.main.refs :as refs]
   [app.main.repo :as rp]
   [app.main.store :as st]
   [app.main.worker :as mw]
   [app.render-wasm.api :as wasm.api]
   [app.render-wasm.shape :as wasm.shape]
   [app.util.i18n :as i18n]
   [app.util.timers :as ts]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.http :as http-mock]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp :refer [local-commit with-persistence]]
   [frontend-tests.tokens.helpers.state :as tohs]
   [okulary.core :as l]
   [potok.v2.core :as ptk]))

(t/use-fixtures :each {:before cthi/reset-idmap!})

(t/deftest rebase-installs-data-and-file-context-together
  (let [id      (uuid/next)
        page-id (uuid/next)
        shape   (uuid/next)
        file    {:data (thp/file-data page-id shape "Old") :version 8}
        state   {:files {id file} :current-file-id id :current-page-id page-id}
        event   (dch/rebase-commits
                 id {:separate-steps true
                     :remote-steps [[{:type :patch-file-context :version 9}]
                                    [{:type :patch-entry :page-id page-id :op :modify
                                      :id shape :set {:name "New"}}]]})
        result  (ptk/update event state)]
    (t/is (= 9 (get-in result [:files id :version])))
    (t/is (= "New" (get-in result [:files id :data :pages-index page-id :objects shape :name])))
    (t/is (nil? (:workspace-undo result)))
    (t/is (nil? (:persistence result)))))

(t/deftest rebase-missing-final-target-does-not-publish-the-prefix
  (let [id    (uuid/next)
        state {:files {id {:data {:pages-index {}} :version 8}}}
        event (dch/rebase-commits
               id {:separate-steps true
                   :remote-steps [[{:type :patch-file-context :version 9}]
                                  [{:type :patch-entry :page-id (uuid/next) :id (uuid/next)
                                    :op :modify :set {:name "Lost"}}]]})]
    (t/is (= state (ptk/update event state)))
    (t/is (:failed @event))
    (t/is (nil? (:changes @event)))))

(t/deftest ^:async rebase-with-failed-proof-does-not-touch-the-renderer
  (let [id      (uuid/next)
        page-id (uuid/next)
        shape   (uuid/next)
        state   {:files {id {:data (thp/file-data page-id shape "Old")}}
                 :current-file-id id :current-page-id page-id}
        calls   (atom 0)
        event   (dch/rebase-commits
                 id {:separate-steps true
                     :remote [{:type :patch-entry :page-id page-id :op :modify
                               :id shape :set {:hidden true}}]
                     :on-applied (fn [_] (throw (js/Error. "Invalid base")))})]
    (await
     (mock/with-mocks*
       {features/active-feature? (mock/stub (fn [_ _] true))
        wasm.shape/process-shape-changes! (mock/stub (fn [_ _] (swap! calls inc)))}
       (let [updated (ptk/update event state)
             events  (atom [])]
         (await (async/observe (ptk/watch event updated (rx/empty))
                               :on-next #(swap! events conj (ptk/type %))))
         (t/is (= state updated))
         (t/is (:failed @event))
         (t/is (= [::dw/reload-current-file] @events))
         (t/is (zero? @calls)))))))

(t/deftest ^:async renderer-sees-only-the-current-page-after-a-successful-rebase
  (let [id       (uuid/next)
        page     (uuid/next)
        other    (uuid/next)
        shape    (uuid/next)
        make     (fn [pid]
                   (-> (thp/file-data pid shape "Old")
                       (get-in [:pages-index pid])
                       (update-in [:objects shape] wasm.shape/create-shape)))
        state    {:files {id {:data {:pages-index {page (make page) other (make other)}}}}
                  :current-file-id id :current-page-id page}
        calls    (atom [])
        apply-to (fn [pid]
                   (let [event   (dch/rebase-commits
                                  id {:separate-steps true
                                      :remote [{:type :patch-entry :page-id pid :op :modify
                                                :id shape :set {:hidden true}}]})
                         updated (ptk/update event state)]
                     (t/is (empty? @calls))
                     (ptk/watch event updated (rx/empty))))]
    (await
     (mock/with-mocks*
       {features/active-feature? (mock/stub (fn [_ _] true))
        wasm.shape/process-shape-changes! (mock/stub (fn [objects changes]
                                                       (swap! calls conj [(get-in objects [shape :hidden])
                                                                          (mapv first changes)])))}
       (apply-to other)
       (t/is (empty? @calls))
       (apply-to page)
       (t/is (= [[true [shape]]] @calls))))))

(t/deftest explicitly-empty-redo-does-not-enter-the-save-buffer
  (let [file-id (uuid/next)
        commit  @(local-commit file-id {:redo-changes []})
        state   {:persistence {:buffer []}}
        result  (ptk/update (#'dps/buffer-commit commit) state)]
    (t/is (empty? (get-in result [:persistence :buffer])))
    (t/is (dps/terminal-status? (:persistence result)))))

(t/deftest ^:async empty-redo-does-not-block-a-save-of-a-real-edit
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$]}]
       (ptk/emit! store
                  (local-commit file-id {:redo-changes []})
                  (local-commit file-id)
                  ::dps/force-persist)
       (await (async/wait-for #(some (fn [[cmd _]] (= :update-file-v2 cmd)) @requests)
                              "the real edit is posted" {:signal requests$}))
       (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                    "the save buffer drains"))
       (let [sent (->> @requests (filter (fn [[cmd _]] (= :update-file-v2 cmd))) first second)]
         (t/is (= 1 (count (:commits sent))))
         (t/is (empty? (get-in @store [:persistence :buffer])))))
     (fn [_ {:keys [revn vern]}]
       (rx/of (thp/save-response revn vern))))))

(t/deftest reopening-restores-only-the-retained-edits-of-the-loaded-file
  (doseq [[status cause-type vern restored?]
          [[:retrying nil 0 true]
           [:saving nil 0 true]
           [:error :offline 0 true]
           [:error :validation 0 false]
           [:retrying nil 1 false]]]
    (t/testing (str status " / " cause-type " / version " vern)
      (let [file-id  (uuid/next)
            page-id  (uuid/next)
            shape-id (uuid/next)
            first-id (uuid/next)
            next-id  (uuid/next)
            other-id (uuid/next)
            shape    (cts/setup-shape {:id shape-id :type :rect :x 0 :y 0})
            file     {:id file-id
                      :vern vern
                      :data {:pages [page-id]
                             :pages-index {page-id {:id page-id :name "Page"
                                                    :objects {uuid/zero
                                                              (cts/setup-shape {:id uuid/zero :type :frame})}}}}}
            pstate   {:status status
                      :error {:cause-type cause-type :commit-id first-id}
                      :queue (into #queue [] [first-id next-id other-id])
                      :index {first-id {:file-id file-id :file-vern 0
                                        :commits [{:redo-changes [{:type :add-obj :id shape-id :obj shape
                                                                   :page-id page-id :parent-id uuid/zero
                                                                   :frame-id uuid/zero}]}]}
                              next-id {:file-id file-id :file-vern 0
                                       :commits [{:redo-changes [(thp/rename page-id shape-id "Retained rectangle")]}]}
                              other-id {:file-id (uuid/next) :file-vern 0
                                        :commits [{:redo-changes [(thp/rename page-id shape-id "Another file")]}]}}}
            state    {:persistence pstate}
            loaded   (ptk/update (#'dw/bundle-fetched {:file file :file-id file-id :thumbnails {}})
                                 state)
            restored (get-in loaded [:files file-id :data :pages-index page-id :objects shape-id])]
        (t/is (= restored? (some? restored)))
        (when restored?
          (t/is (= "Retained rectangle" (:name restored))
                "queued edits apply in order and exclude other files"))
        (if (zero? vern)
          (t/is (identical? pstate (:persistence loaded))
                "restoring the editor must preserve the save queue")
          (t/is (= [[] [] (get-in pstate [:index other-id :commits])]
                   (mapv #(get-in loaded [:persistence :index % :commits]) [first-id next-id other-id]))
                "the commits made on the replaced version are forgotten"))))))

;; Scenario: a file loads again while an edit of it waits in the buffer.
;; Proves: buffered edits apply too, after the queued ones, and those of
;; other files do not.
(t/deftest reopening-restores-the-buffered-edits-after-the-queued-ones
  (let [file-id   (uuid/next)
        page-id   (uuid/next)
        commit-id (uuid/next)
        file      {:id file-id
                   :vern 0
                   :data {:pages [page-id]
                          :pages-index {page-id {:id page-id :name "Page"
                                                 :objects {uuid/zero
                                                           (cts/setup-shape {:id uuid/zero :type :frame})}}}}}
        pstate    {:status :saving
                   :queue (into #queue [] [commit-id])
                   :index {commit-id {:file-id file-id :file-vern 0
                                      :commits [{:redo-changes [(thp/rename page-id uuid/zero "Queued")]}]}}
                   :buffer [{:file-id file-id :file-vern 0 :redo-changes [(thp/rename page-id uuid/zero "Buffered")]}
                            {:file-id (uuid/next) :file-vern 0 :redo-changes [(thp/rename page-id uuid/zero "Another file")]}]}
        loaded    (ptk/update (#'dw/bundle-fetched {:file file :file-id file-id :thumbnails {}})
                              {:persistence pstate})]
    (t/is (= "Buffered"
             (get-in loaded [:files file-id :data :pages-index page-id :objects uuid/zero :name])))))

;; Scenario: a queued edit no longer applies to the data the server sent, so
;; replaying it throws. Proves: the file still opens, as the server sent it,
;; and the edits stay queued.
(t/deftest reopening-with-an-edit-that-no-longer-applies-keeps-the-server-file
  (let [file-id   (uuid/next)
        page-id   (uuid/next)
        commit-id (uuid/next)
        data      {:pages [page-id]
                   :pages-index {page-id {:id page-id :name "Page"
                                          :objects {uuid/zero
                                                    (cts/setup-shape {:id uuid/zero :type :frame})}}}}
        file      {:id file-id :vern 0 :data data}
        pstate    {:status :saving
                   :queue (into #queue [] [commit-id])
                   :index {commit-id {:file-id file-id :file-vern 0
                                      :commits [{:redo-changes [{:type :mod-obj :id uuid/zero :page-id page-id
                                                                 :operations [{:type :no-longer-supported}]}]}]}}}
        loaded    (ptk/update (#'dw/bundle-fetched {:file file :file-id file-id :thumbnails {}})
                              {:persistence pstate})]
    (t/is (identical? data (get-in loaded [:files file-id :data])))
    (t/is (identical? pstate (:persistence loaded)))))

;; Scenario: a queued edit carries the frontend-only :validate-shapes change
;; and the loaded data would fail it (the root lists a missing child). The
;; pending replay has no libraries, so the validation is skipped and the edit
;; still shows in the loaded data.
(t/deftest reopening-restores-a-pending-edit-without-validating-it
  (let [file-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        commit-id (uuid/next)
        data      {:pages [page-id]
                   :pages-index {page-id {:id page-id :name "Page"
                                          :objects {uuid/zero
                                                    (cts/setup-shape {:id uuid/zero :type :frame
                                                                      :shapes [shape-id (uuid/next)]})
                                                    shape-id
                                                    (cts/setup-shape {:id shape-id :type :rect :name "Original"
                                                                      :parent-id uuid/zero :frame-id uuid/zero})}}}}
        file      {:id file-id :vern 0 :data data}
        pstate    {:status :saving
                   :queue (into #queue [] [commit-id])
                   :index {commit-id {:file-id file-id :file-vern 0
                                      :commits [{:redo-changes [(thp/rename page-id shape-id "Edited")
                                                                {:type :validate-shapes
                                                                 :page-id page-id
                                                                 :shape-ids [uuid/zero]
                                                                 :context "test"}]}]}}}
        loaded    (ptk/update (#'dw/bundle-fetched {:file file :file-id file-id :thumbnails {}})
                              {:persistence pstate})]
    (t/is (= "Edited"
             (get-in loaded [:files file-id :data :pages-index page-id :objects shape-id :name])))))

(defn- ^:async run-read-only-phases
  "Drives the read-only save scenario presuming asynchronous APIs: every
  phase emits its triggers, awaits the transport round-trip, and only
  then asserts the observed state."
  [store response requests file-id read-only-event errors]
  (ptk/emit! store (dps/initialize-persistence)
             (local-commit file-id)
             read-only-event
             ::dps/force-persist)
  (await (async/await-response requests response (thp/save-response 0)))
  (t/is (= :saved (get-in @store [:persistence :status])))
  (t/is (empty? (get-in @store [:persistence :queue])))

  (ptk/emit! store (drw/context-restored)
             #(assoc-in % [:workspace-global :read-only?] false)
             (local-commit file-id)
             ::dps/force-persist)
  (await (async/await-response requests response (thp/save-response 1)))
  (t/is (= :saved (get-in @store [:persistence :status])))
  (t/is (empty? (get-in @store [:persistence :queue])))
  (t/is (empty? @errors)))

(defn- ^:async check-read-only-save
  "Saves a queued edit while the file is read-only and verifies that the edit
  is persisted once the restriction is lifted.

  Scenario: with persistence initialized, queue an edit, switch the file to
  read-only (`read-only-event`), and force persistence — the edit goes out
  and is acknowledged. Then restore an editable context, queue another edit
  and persist again. Both saves land in order with no reported errors.
  Proves: read-only defers writes without dropping them, and resumption
  picks up where it left off."
  [read-only-event]
  (let [file-id  (uuid/next)
        response (rx/subject)
        requests (atom [])
        errors   (atom [])
        store    (ptk/store {:state {:permissions {:can-edit true}
                                     :files {file-id {:id file-id :revn 0}}}
                             :on-error #(swap! errors conj %)})]

    (mock/with-mocks*
      {rp/cmd!          (mock/stub (fn [cmd params]
                                     (let [req (->> response (rx/take 1) (rx/observe-on :async))]
                                       (swap! requests conj {:cmd cmd :params params :req req})
                                       req)))
       st/ongoing-tasks (atom #{})}
      (try
        (await (run-read-only-phases store response requests file-id read-only-event errors))
        (finally
          (rx/dispose! store)
          (rx/end! response))))))

;; Variant: the file goes read-only through render context loss.
(t/deftest ^:async queued-edits-save-after-context-loss
  (await (check-read-only-save (drw/context-lost))))

;; Variant: the file goes read-only through the workspace flag.
(t/deftest ^:async queued-edits-save-in-read-only-mode
  (await (check-read-only-save #(assoc-in % [:workspace-global :read-only?] true))))

;; Variant: the file goes read-only through preview mode.
(t/deftest ^:async queued-edits-save-in-read-only-preview-mode
  (await (check-read-only-save #(assoc % :workspace-global {:read-only? true
                                                            :preview-id (uuid/next)}))))

;; Scenario: the open file is a historical preview (read-only with a preview
;; id). Attempting a commit there must produce nothing observable: the gate
;; answers refusals with an empty stream (never nil), so the test observes
;; termination instead of branching on nil. Previews cannot create local
;; commits. Proves: the read-only preview gate holds at the watch level.
(t/deftest ^:async historical-preview-cannot-create-local-commits
  (let [file-id (uuid/next)
        output  (atom [])
        state   {:current-file-id file-id
                 :permissions {:can-edit true}
                 :files {file-id {:id file-id :revn 0 :vern 0}}
                 :workspace-global {:read-only? true :preview-id (uuid/next)}}
        event   (dch/commit-changes {:redo-changes [] :undo-changes []})]
    (await (async/observe (ptk/watch event state (rx/empty))
                          :on-next #(swap! output conj %)))
    (t/is (empty? @output))))

;; Watchdog: stalled-save detection.
;;
;; Production contract under test (`app.main.data.persistence`,
;; `saving-stall-timeout-ms` = 5 minutes):
;; - A request unanswered past the deadline reports once as
;;   `:saving-stalled` (a `handled-exception` audit event) and never
;;   repeats for the same stall (`:stall-reported`).
;; - Any completed save resets the clock: a later stall reports again.
;; - Edits queued behind a stall are preserved; an already failed save is
;;   not re-reported as a stall.
;;
;; Emulation model — the fixture freezes the three inputs the watchdog
;; reads, so each test scripts time by hand:
;; - clock (`ct/now`): an atom. The test sets the time; time never flows.
;; - ticks (`rx/interval`): a subject. Each push runs one watchdog pass.
;; - network (`rp/cmd!`): answered when the test pushes into `:response`
;;   (scenario timing stays in test hands); delivery is asynchronous, so
;;   every phase awaits its effects before asserting them.
;; - reports (`errors/generate-report`/`submit-report`): recorded into
;;   atoms for assertions; nothing leaves the test. Thunk reports are
;;   evaluated through the `generate-report` double, mirroring production
;;   (granted reports build, suppressed ones never exist here).
;;
;; Reading the tests below: every assert block is preceded by quiescence —
;; `wait-for` on its presence-conditions, or a bare `settle` tick when it
;; asserts only absence.
(defn- with-watchdog
  "Async fixture for the persistence watchdog tests: mocks the clock, timers
  and RPC transport, and runs `f` with persistence initialized.

  Evaluates to a promise resolving once `f` settles and teardown completes;
  `await` it from an `^:async` test. The transport answers when the test
  pushes into `:response` (scenario timing stays in test hands); delivery is
  asynchronous — a promise microtask (`observe-on :asap`), so no timer can
  race it — and the `:answers` atom lists the answers already delivered to
  the pipeline, so await each effect — via `wait-for` — before asserting it.
  `f` is awaited (usually an `^:async` fn)."
  [f]
  (let [clock    (atom 0)
        ticks    (rx/subject)
        response (rx/subject)
        answers  (atom [])
        requests (atom [])
        reports  (atom [])
        causes   (atom [])
        file-id  (uuid/next)
        store    (ptk/store {:state {:current-file-id file-id
                                     :permissions {:can-edit true}
                                     :files {file-id {:id file-id :revn 0}}}
                             :on-error #(t/is false (str %))})]
    (mock/with-mocks*
      {ct/now                 (mock/stub #(ct/inst @clock))
       rx/interval            (mock/stub (fn [_] ticks))
       rp/cmd!                (mock/stub (fn [cmd params]
                                           (swap! requests conj {:cmd cmd :params params})
                                           (->> response
                                                (rx/take 1)
                                                (rx/observe-on :asap)
                                                (rx/tap #(swap! answers conj %)))))
       st/state               store
       errors/generate-report (fn [cause & _]
                                (swap! causes conj cause)
                                "report")
       errors/submit-report   (fn [& params]
                                ;; Mirrors production: a granted report builds
                                ;; its payload through `generate-report`, so a
                                ;; thunk report is evaluated here while a
                                ;; string report is recorded as it arrives.
                                (let [m (apply hash-map params)]
                                  (swap! reports conj m)
                                  (when (fn? (:report m))
                                    ((:report m)))))
       st/ongoing-tasks       (atom #{})}
      (try
        (ptk/emit! store (dps/initialize-persistence))
        (await (f {:clock clock :ticks ticks :response response :answers answers
                   :requests requests :causes causes :reports reports
                   :store store :file-id file-id}))
        (finally
          (rx/dispose! store)
          (rx/end! ticks)
          (rx/end! response))))))

;; Scenario: persistence sits in a non-terminal status with an empty
;; queue past the deadline (a status transition racing the queue drain).
;; The watchdog must stay silent: with nothing queued there is nothing
;; stalled to report. Proves: no false-positive stall reports on an
;; empty queue.
(t/deftest ^:async empty-queue-never-reports-a-stall
  (await
   (with-watchdog
     (^:async fn [{:keys [clock ticks reports store]}]
       (ptk/emit! store (#'dps/update-status :pending))
       (reset! clock 300001)
       (rx/push! ticks :tick)
       (await (async/settle))
       (t/is (empty? @reports) "an empty queue is never a stall")))))

;; Scenario: the network hangs. One save goes out and is never answered.
;; Five minutes pass with no report (the deadline is exclusive); one second
;; later, with more edits piled behind the stalled request, the tick reports
;; the stall exactly once — as `handled-exception`, carrying the file id and
;; the lost render context — and later ticks repeat nothing while both edits
;; stay queued. Proves: one report per stall, no lost edits.
(t/deftest ^:async stalled-request-is-reported-once-without-discarding-edits
  (await
   (with-watchdog
     (^:async fn [{:keys [clock ticks reports causes store file-id]}]
       ;; Phase 1 — at exactly five minutes the deadline has not elapsed: silence.
       (ptk/emit! store (local-commit file-id) ::dps/force-persist)
       (reset! clock 300000)
       (rx/push! ticks :tick)
       (await (async/settle))
       (t/is (empty? @reports) "Five minutes must elapse before reporting")

       ;; Phase 2 — one second past the deadline the stall reports exactly once.
       ;; More local edits must not reset the stalled request's clock.
       (reset! clock 300001)
       (ptk/emit! store (drw/context-lost)
                  (local-commit file-id) ::dps/force-persist)
       (rx/push! ticks :tick)
       (await (async/wait-for #(= 1 (count @reports)) "stall report"))
       (t/is (= 1 (count @reports)))
       (t/is (= "handled-exception" (:event-name (first @reports))))
       (let [data (ex-data (first @causes))]
         (t/is (= :saving-stalled (:code data)))
         (t/is (= file-id (:file-id data)))
         (t/is (true? (:render-context-lost? data))))

       ;; Phase 3 — long after: no repeat, both edits still queued.
       (reset! clock 900000)
       (rx/push! ticks :tick)
       (await (async/settle))
       (t/is (= 1 (count @reports)) "Do not repeat a report for the same stall")
       (t/is (= :saving (get-in @store [:persistence :status])))
       (t/is (= 2 (count (get-in @store [:persistence :queue]))))))))

;; Scenario: answers arrive, then stop. Two commits share the first request;
;; awaiting its landing advances the queue and starts the second request, so
;; the tick finds progress and stays silent. Left hanging past a fresh
;; deadline it reports once; answering it saves the file and silences the
;; watchdog; a later hang reports again. Proves: progress resets the clock,
;; and every new stall earns its own report.
;;
;; Note the waits: `answer!` resolves once the answer reaches the pipeline,
;; so each tick must still observe the completed save — the store wait is
;; what separates "answered" from "completed".
(t/deftest ^:async successful-saves-reset-the-stall-clock-and-allow-a-new-report
  (await
   (with-watchdog
     (^:async fn [{:keys [clock ticks reports response answers store file-id]}]
       (ptk/emit! store (local-commit file-id) ::dps/force-persist
                  (local-commit file-id) ::dps/force-persist)
       ;; Phase 1 — two commits share the first request; its landing starts the second.
       (reset! clock 290000)
       (await (thp/answer! response answers (thp/save-response 0)))
       (await (async/wait-for-store store #(= 1 (count (get-in @store [:persistence :queue])))
                                    "first save lands, second request starts"))
       (reset! clock 300001)
       (rx/push! ticks :tick)
       (await (async/settle))
       (t/is (empty? @reports) "The queue is making progress")

       ;; Phase 2 — the second request hangs past its own fresh deadline.
       (reset! clock 590001)
       (rx/push! ticks :tick)
       (await (async/wait-for #(= 1 (count @reports)) "second request stalls"))
       (t/is (= 1 (count @reports)) "The second request has now stalled")

       (await (thp/answer! response answers (thp/save-response 1)))
       (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                (empty? (get-in @store [:persistence :queue])))
                                    "second save lands"))
       (t/is (= :saved (get-in @store [:persistence :status])))
       ;; Phase 3 — answering saves the file: the tick stays silent.
       (reset! clock 1000000)
       (rx/push! ticks :tick)
       (t/is (= 1 (count @reports)) "A saved file must not be reported")

       (ptk/emit! store (local-commit file-id) ::dps/force-persist)
       ;; Phase 4 — a later hang is a new stall with its own report.
       (reset! clock 1300001)
       (rx/push! ticks :tick)
       (await (async/wait-for #(= 2 (count @reports)) "later stall reports again"))
       (t/is (= 2 (count @reports)) "A later stall gets its own report")))))

;; Scenario: no network request exists at all — an edit sits `:pending`
;; locally without being sent. The watchdog still tracks it against the
;; original deadline (re-marking `:pending` does not push it): an idle
;; file never reports, an aged pending edit reports once, and once the
;; save fails outright the watchdog stands down — failures belong to the
;; save path, never twice. Proves: pending edits are watched without
;; extending deadlines, and failures are not re-reported as stalls.
(t/deftest ^:async pending-edits-are-monitored-without-extending-the-deadline
  (await
   (with-watchdog
     (^:async fn [{:keys [clock ticks reports store file-id]}]
       ;; Phase 1 — idle: nothing queued, nothing reported.
       (rx/push! ticks :tick)
       (await (async/settle))
       (t/is (empty? @reports) "An idle file must not be reported")
       ;; Phase 2 — a queued (yet unsent) edit ages into one report, and
       ;; re-marking pending does not extend its deadline.
       (let [id (uuid/next)]
         (ptk/emit! store
                    #(assoc % :persistence {:queue (conj #queue [] id)
                                            :index {id {:id id :file-id file-id}}})))
       (ptk/emit! store (#'dps/update-status :pending))
       (reset! clock 300001)
       (ptk/emit! store (#'dps/update-status :pending))
       (rx/push! ticks :tick)
       (await (async/wait-for #(= 1 (count @reports)) "pending edit ages into a report"))
       (t/is (= 1 (count @reports)))
       ;; Phase 3 — an outright failure is not a stall: no second report.
       (ptk/emit! store (#'dps/update-status :error))
       (reset! clock 900000)
       (rx/push! ticks :tick)
       (await (async/settle))
       (t/is (= 1 (count @reports)) "Do not report an already failed save")))))

;; Scenario: initializing twice must replace the watchdog instead of stacking
;; it — a single active timer at all times, zero after teardown. Proves:
;; reinitialization swaps the timer subscription instead of leaking it.
;; (Fully synchronous bodies need no awaits; the promise shell still
;; guarantees restore and completion.)
(t/deftest ^:async reinitializing-persistence-replaces-the-watchdog
  (await
   (let [active-timers (atom 0)
         ticks         (rx/subject)
         store         (ptk/store {:state {} :on-error #(t/is false (str %))})]
     (mock/with-mocks*
       {rx/interval (mock/stub
                     (fn [_]
                       (rx/create
                        (fn [subscriber]
                          (swap! active-timers inc)
                          (let [subscription (.subscribe ticks subscriber)]
                            (fn []
                              (rx/dispose! subscription)
                              (swap! active-timers dec)))))))
        st/ongoing-tasks (atom #{})}
       (try
         (ptk/emit! store (dps/initialize-persistence))
         (t/is (= 1 @active-timers))
         (ptk/emit! store (dps/initialize-persistence))
         (t/is (= 1 @active-timers))
         (finally
           (rx/dispose! store)
           (rx/end! ticks)
           (t/is (zero? @active-timers))))))))

;; Scenario: the first send fails transiently and the retry resend hangs
;; forever inside the `:retrying` episode. Past the 5-minute deadline the
;; watchdog must still report the stall exactly once — and never repeat
;; it — while the queued edit is preserved. Proves: the watchdog sees
;; hung resends; a `:retrying` episode cannot deadlock silently.
(t/deftest ^:async hung-retry-resend-is-reported-as-a-stall
  (let [calls   (atom 0)
        timer-s (rx/subject)]
    (await
     (with-watchdog
       (^:async fn [{:keys [clock ticks reports causes requests requests$ store file-id]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [_] timer-s))
             rp/cmd!  (mock/stub (fn [cmd params]
                                   (swap! requests conj {:cmd cmd :params params})
                                   (if (= 1 (swap! calls inc))
                                     (rx/throw (ex-info "offline" {:type :offline}))
                                     ;; The resend hangs forever: the subject
                                     ;; is never answered nor failed.
                                     (rx/subject))))}
            ;; Phase 1 — first send fails transiently; the episode parks
            ;; on the hand-fired timer.
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                         "transient failure retries"))
            (t/is (= 1 (count @requests)))
            ;; Phase 2 — the timer fires and the resend goes out, hanging.
            (rx/push! timer-s :tick)
            (await (async/wait-for #(= 2 (count @requests)) "retry resends" {:signal requests$}))
            (t/is (= :retrying (get-in @store [:persistence :status])))
            ;; Phase 3 — past the deadline the watchdog reports the stall
            ;; once, keeping the queued edit.
            (reset! clock 300001)
            (rx/push! ticks :tick)
            (await (async/wait-for #(= 1 (count @reports)) "hung resend stalls"))
            (t/is (= 1 (count @reports)))
            (t/is (= "handled-exception" (:event-name (first @reports))))
            (t/is (= :saving-stalled (:code (ex-data (first @causes)))))
            (t/is (= :retrying (get-in @store [:persistence :status])))
            (t/is (= 1 (count (get-in @store [:persistence :queue]))))
            ;; Phase 4 — later ticks repeat nothing for the same stall.
            (reset! clock 900000)
            (rx/push! ticks :tick)
            (await (async/settle))
            (t/is (= 1 (count @reports)) "Do not repeat a report for the same stall")
            (rx/end! timer-s))))))))

;; Save pipeline tests.
;;
;; Production contract under test (`app.main.data.persistence`):
;; - Commits queue locally and flush in order; every request carries the
;;   queued changes exactly once (no resends of active requests, no drops).
;; - Without edit permission nothing is sent and the failure flashes.
;; - Transport failures and malformed answers (`nil`, empty, bad revision)
;;   fail the save but preserve the queue for retry.
;; - Initialization recovers gracefully: dangling runners error instead of
;;   skipping, unsent commits are picked up, unknown outcomes are sent again
;;   under the same commit id.
;;
;; Same async pattern as the watchdog tests: triggers stay bare, every
;; assert block is preceded by `wait-for` on its leading signal (or a bare
;; `settle` tick when it asserts only absence). The fixture is
;; `with-persistence` (`frontend-tests.helpers.persistence`).

(t/deftest ^:async a-save-sends-forward-changes-when-there-is-no-local-inverse
  (await
   (with-persistence
     (^:async fn [{:keys [file-id session-id response answers requests requests$ store]}]
       (let [commit (local-commit file-id)]
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the save is sent" {:signal requests$}))
         (t/is (= [[:update-file-v2
                    {:id file-id :session-id session-id :revn 0 :vern 0 :features #{}
                     :commits [{:commit-id (:id @commit)
                                :base-revn 0 :undo-group nil :tags []
                                :changes (:redo-changes @commit)}]}]]
                  @requests))
         (await (thp/answer! response answers (thp/save-response 0)))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the save lands")))))))

(t/deftest ^:async a-queue-entry-emptied-by-a-restore-is-not-sent
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests store]}]
       ;; The file may no longer have a loaded version when this entry
       ;; reaches the head of the queue.
       (let [entry (pcm/queue-entry [@(local-commit file-id)])
             id    (:id entry)]
         (ptk/emit! store
                    #(assoc % :persistence {:queue (conj #queue [] id)
                                            :index {id (assoc entry :commits [])}
                                            :status :saving})
                    (dps/initialize-persistence))
         (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                  (empty? (get-in @store [:persistence :queue])))
                                      "the empty entry is acknowledged"))
         (t/is (empty? @requests)))))))

(t/deftest ^:async a-backend-without-the-new-save-command-does-not-lose-pending-edits
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests store]}]
       (await
        (mock/with-mocks*
          {refs/persistence (l/derived :persistence store)}
          (ptk/emit! store (local-commit file-id) ::dps/force-persist)
          (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                       "the missing endpoint fails the save"))
          (let [failure (atom nil)]
            (await (async/observe (dps/wait-persisted-or-error)
                                  :on-error #(reset! failure (ex-data %))))
            (t/is (= :not-found (:cause-type @failure))))
          (t/is (= 1 (count (get-in @store [:persistence :queue]))))
          (t/is (= [:update-file-v2] (mapv first @requests))
                "the save must not fall back to the old command"))))
     (fn [_ _]
       (rp/handle-response {:status 404 :body {:type :not-found}
                            :uri "https://penpot.example.com/api/main/methods/update-file-v2"})))))

;; Scenario: edit permission is revoked with an edit queued. The save fails
;; without sending anything, the queue keeps the edit and the user is
;; notified once, so `wait-persisted-or-error` still rejects and nothing is
;; snapshotted from unsaved state. Proves: permission loss fails safe.
(t/deftest ^:async permission-loss-retains-the-queue-and-notifies-once
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests failures store]}]
       (ptk/emit! store (local-commit file-id)
                  #(assoc-in % [:permissions :can-edit] false)
                  ::dps/force-persist)
       (await (async/wait-for-store store #(and (= :error (get-in @store [:persistence :status]))
                                                (= 1 (count (get-in @store [:persistence :queue]))))
                                    "permission loss fails the save"))
       (t/is (= :error (get-in @store [:persistence :status])))
       (t/is (= 1 (count (get-in @store [:persistence :queue])))
             "the undeliverable edit is retained, so waiters keep rejecting")
       (t/is (empty? @requests))
       (t/is (= 1 (count @failures)))))))

;; Scenario: the same terminal failure, then the user opens a file again.
;; Opening a file releases the edit that can never be saved and settles the
;; editor, instead of leaving it halted until a reload. Proves: the halt does
;; not outlive the visit that caused it.
(t/deftest ^:async opening-a-file-again-releases-a-terminal-failure
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests failures store]}]
       (ptk/emit! store (local-commit file-id)
                  #(assoc-in % [:permissions :can-edit] false)
                  ::dps/force-persist)
       (await (async/wait-for-store store #(and (= :error (get-in @store [:persistence :status]))
                                                (= 1 (count (get-in @store [:persistence :queue]))))
                                    "the save fails terminally"))
       ;; Edit rights come back: a team-role change is one of the two real
       ;; recovery triggers (the other is opening a file, whose event does
       ;; real work and is not usable as a bare signal here).
       (ptk/emit! store
                  #(assoc-in % [:permissions :can-edit] true)
                  (ptk/data-event :app.main.data.common/change-team-role))
       (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                (empty? (get-in @store [:persistence :queue])))
                                    "re-entering the file settles the queue"))
       (t/is (nil? (get-in @store [:persistence :error]))
             "the halt is cleared once the user comes back")
       (t/is (empty? @requests)
             "the edit that cannot be saved is not replayed on re-entry")
       (t/is (= 1 (count @failures)) "the user is still notified exactly once")))))

;; Scenario: the user renames a shape and is made a viewer before the save,
;; so it fails for lost permission; the role event comes again, then edit
;; rights return. Proves: the edit is kept while the user is a viewer, and
;; released with edit rights back, the file goes back to the server's data
;; and the history loses the edit, so the canvas never shows a change the
;; server does not have.
(t/deftest ^:async regaining-edit-rights-reverts-the-released-edit
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests failures store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             commit   (thp/rename-commit file-id page-id shape-id "A" "B")]
         (ptk/emit! store
                    (thp/open-file file-id page-id (thp/file-data page-id shape-id "B"))
                    #(assoc % :workspace-undo {:items [(thp/undo-entry commit)] :index 0})
                    commit
                    #(assoc-in % [:permissions :can-edit] false)
                    ::dps/force-persist)
         (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                      "lost permission fails the save"))

         (ptk/emit! store (ptk/data-event :app.main.data.common/change-team-role))
         (await (async/settle))
         (t/is (= 1 (count (get-in @store [:persistence :queue])))
               "a viewer keeps the edit")
         (t/is (= "B" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= 2 (count @failures))
               "the count notice shows again over the role change notice")

         (ptk/emit! store
                    #(assoc-in % [:permissions :can-edit] true)
                    (ptk/data-event :app.main.data.common/change-team-role))
         (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                  (empty? (get-in @store [:persistence :queue])))
                                      "edit rights back release the edit"))
         (t/is (= "A" (thp/shape-name store file-id page-id shape-id))
               "the file shows the server's data")
         (t/is (empty? (get-in @store [:workspace-undo :items]))
               "the released edit leaves the history")
         (t/is (empty? @requests) "the released edit is not sent"))))))

;; Scenario: the open file belongs to team A and its save failed for lost
;; permission. The user's permissions then change in team B, another team
;; open in no file. Proves: a change in team B neither releases the queued
;; edit nor reverts the canvas; the same change in team A does.
(t/deftest ^:async a-permissions-change-in-another-team-keeps-the-failed-edit
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests failures store]}]
       (let [page-id    (uuid/next)
             shape-id   (uuid/next)
             team-a     (uuid/next)
             team-b     (uuid/next)
             commit     (thp/rename-commit file-id page-id shape-id "A" "B")
             can-edit   {:is-owner true :is-admin true :can-edit true}]
         (ptk/emit! store
                    #(assoc % :current-team-id team-a)
                    (thp/open-file file-id page-id (thp/file-data page-id shape-id "B"))
                    #(assoc % :workspace-undo {:items [(thp/undo-entry commit)] :index 0})
                    commit
                    #(assoc-in % [:permissions :can-edit] false)
                    ::dps/force-persist)
         (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                      "lost permission fails the save"))

         (ptk/emit! store
                    #(assoc-in % [:permissions :can-edit] true)
                    (dc/change-team-permissions {:team-id team-b :permissions can-edit}))
         (await (async/settle))
         (t/is (= :error (get-in @store [:persistence :status]))
               "a change in team B leaves the failure in place")
         (t/is (= 1 (count (get-in @store [:persistence :queue])))
               "the edit stays queued")
         (t/is (= "B" (thp/shape-name store file-id page-id shape-id))
               "the canvas keeps the edit")
         (t/is (= 1 (count @failures)) "no notice for a change in team B")

         (ptk/emit! store (dc/change-team-permissions {:team-id team-a :permissions can-edit}))
         (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                  (empty? (get-in @store [:persistence :queue])))
                                      "the same change in team A releases the edit"))
         (t/is (= "A" (thp/shape-name store file-id page-id shape-id)))
         (t/is (empty? @requests) "the released edit is not sent"))))))

(t/deftest open-file-team-change-matches-only-the-open-file-team
  (let [team-a (uuid/next)
        team-b (uuid/next)
        state  {:current-team-id team-a}]
    (t/is (dps/open-file-team-change? state (dc/change-team-role {:team-id team-a :role :viewer})))
    (t/is (dps/open-file-team-change? state (dc/change-team-permissions {:team-id team-a :permissions {}})))
    (t/is (not (dps/open-file-team-change? state (dc/change-team-role {:team-id team-b :role :viewer}))))
    (t/is (not (dps/open-file-team-change? state (dc/change-team-permissions {:team-id team-b :permissions {}}))))
    (t/is (not (dps/open-file-team-change? state (ptk/data-event ::dps/resume-persistence {:team-id team-a})))
          "only team permission changes count")))

;; Answers every save with an unexpected server error, a terminal failure.
(defn- server-error
  [_ _]
  (rp/handle-response {:status 500
                       :body {:type :server-error :code :unhandled}
                       :uri "https://penpot.example.com/api/main/methods/update-file"}))

;; Scenario: the user is in the Inspect tab (read-only) when a save fails
;; terminally, then goes back to Design while the dialog is up. The
;; workspace stays read-only until the failure is released, and then takes
;; the mode the user last asked for. Proves: the lock does not lose the
;; read-only mode the workspace had.
(t/deftest ^:async a-failed-save-locks-the-workspace-until-it-recovers
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (ptk/emit! store #(assoc-in % [:workspace-global :read-only?] true)
                  (local-commit file-id)
                  ::dps/force-persist)
       (await (async/wait-for-store store #(some? (get-in @store [:workspace-global :persistence-lock]))
                                    "the failed save locks the workspace"))
       (t/is (true? (get-in @store [:workspace-global :read-only?])))
       (t/is (true? (get-in @store [:workspace-global :persistence-lock :read-only?])))

       (ptk/emit! store (dwc/set-workspace-read-only false))
       (await (async/wait-for-store store #(false? (get-in @store [:workspace-global :persistence-lock :read-only?]))
                                    "the requested mode is kept for later"))
       (t/is (true? (get-in @store [:workspace-global :read-only?]))
             "the workspace stays read-only while saves fail")

       (ptk/emit! store (ptk/data-event :app.main.data.common/change-team-role))
       (await (async/wait-for-store store #(nil? (get-in @store [:workspace-global :persistence-lock]))
                                    "recovery lifts the lock"))
       (t/is (false? (get-in @store [:workspace-global :read-only?]))
             "the workspace takes the mode the user asked for"))
     server-error)))

;; Scenario: the user is made a viewer while an edit waits to be saved. The
;; save fails for lost permission, but the workspace is already read-only
;; for a viewer: no lock and no dialog, only the failure toast. Proves: a
;; viewer is never blocked from looking at the file.
(t/deftest ^:async a-viewer-is-not-locked-by-a-failed-save
  (await
   (with-persistence
     (^:async fn [{:keys [file-id failures store]}]
       (ptk/emit! store (local-commit file-id)
                  #(assoc-in % [:permissions :can-edit] false)
                  ::dps/force-persist)
       (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                    "lost permission fails the save"))
       (await (async/settle))
       (t/is (nil? (get-in @store [:workspace-global :persistence-lock])))
       (t/is (nil? (get-in @store [:workspace-global :read-only?])))
       (t/is (= 1 (count @failures)) "the user is told by the toast")))))

;; Scenario: saves fail, then the WebGL context is lost, then saves recover
;; before the context comes back. Proves: lifting the save lock does not
;; unlock a workspace the lost context still holds read-only.
(t/deftest ^:async a-lost-render-context-outlasts-the-save-lock
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (ptk/emit! store (local-commit file-id) ::dps/force-persist)
       (await (async/wait-for-store store #(some? (get-in @store [:workspace-global :persistence-lock]))
                                    "the failed save locks the workspace"))
       (ptk/emit! store (drw/context-lost)
                  (ptk/data-event :app.main.data.common/change-team-role))
       (await (async/wait-for-store store #(nil? (get-in @store [:workspace-global :persistence-lock]))
                                    "recovery lifts the save lock"))
       (t/is (true? (get-in @store [:workspace-global :read-only?]))
             "the lost context keeps the workspace read-only")

       (ptk/emit! store (drw/context-restored))
       (await (async/wait-for-store store #(false? (get-in @store [:workspace-global :read-only?]))
                                    "the restored context brings back the first mode")))
     server-error)))

;; Scenario: two files have pending edits and the first send fails
;; terminally. Opening a file again releases the failed file, the other file
;; still saves, and the editor settles saved instead of staying halted.
;; Proves: one file that cannot be saved does not block every other file.
(t/deftest ^:async terminal-failure-does-not-block-other-files
  (let [files (into [] (repeatedly 2 uuid/next))
        sends (atom 0)]
    (await
     (with-persistence
       (^:async fn [{:keys [requests requests$ store]}]
         (ptk/emit! store
                    #(assoc % :files (into (:files %)
                                           (map (fn [id] [id {:id id :revn 0}]))
                                           files))
                    (local-commit (nth files 0))
                    (local-commit (nth files 1))
                    ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "the first file is sent" {:signal requests$}))
         (let [failed-file (get-in (second (first @requests)) [:id])]
           (await (async/wait-for-store store #(and (= :error (get-in @store [:persistence :status]))
                                                    (not (empty? (get-in @store [:persistence :queue]))))
                                        "the terminal failure retains the queue"))
           ;; The user acts again: recovery releases the failed file and drains
           ;; the rest.
           (ptk/emit! store (ptk/data-event :app.main.data.common/change-team-role))
           (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                    (empty? (get-in @store [:persistence :queue])))
                                        "the released file frees the rest of the queue"))
           (t/is (= 2 (count @requests))
                 "the other file was saved after the failed one was released")
           (t/is (= 1 (count (filter #(= failed-file (get-in (second %) [:id])) @requests)))
                 "the failed file is sent once, never replayed")))
       (fn [_ _]
         ;; Fail the first send terminally and answer the rest inline, so no
         ;; hot-subject race can swallow the answer.
         (if (= 1 (swap! sends inc))
           (rx/throw (ex-info "rejected" {:type :validation :code :invalid-data}))
           (rx/of (thp/save-response 0))))))))

(defn- check-save-failure-warning
  "Fails a queued save with `cause-type` and asserts the hint shown to the
  user; authentication failures have their own UI and must stay silent.

  The authentication flow logs out and shows a warning 500 ms later, both
  on the global store. Both are mocked: run for real, they fire after the
  test ends and reach the `rp/cmd!` stub of a later test."
  [cause-type]
  (with-persistence
    (^:async fn [{:keys [file-id response store]}]
      (let [notifications (atom [])
            logouts       (atom 0)]
        (await
         (mock/with-mocks*
           {errors/flash (fn [& params]
                           (swap! notifications conj (apply hash-map params)))
            i18n/tr      (mock/stub #(str "translated:" %))
            da/logout    (mock/stub #(do (swap! logouts inc)
                                         (ptk/data-event ::logout)))
            ts/schedule  mock/noop}
           (ptk/emit! store (local-commit file-id) ::dps/force-persist)
           (.error response (ex-info "Raw transport details" {:type cause-type}))
           (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                        "failed request errors the save"))
           (t/is (= :error (get-in @store [:persistence :status])))
           (let [data (get-in @store [:persistence :error])]
             (ptk/handle-error (assoc data ::errors/instance (ex-info "Save failed" data))))
           (if (= cause-type :authentication)
             (do (await (async/settle))
                 (t/is (empty? @notifications))
                 (t/is (= 1 @logouts)))
             (do (await (async/wait-for #(seq @notifications) "save-failure toast"))
                 (t/is (= ["translated:errors.save-failed"]
                          (mapv :hint @notifications)))))))))))

;; Variant: an authentication failure stays silent (own UI flow).
(t/deftest ^:async authentication-save-failure-shows-no-warning
  (await (check-save-failure-warning :authentication)))

;; NOTE: the `:network` and `:offline` warning variants lived here while
;; transport failures went straight to `:error`. Transient failures now
;; retry instead, so their coverage moved to the retry tests below (and to
;; the exhaustion test for the terminal toast).

;; The transient/terminal classification is pure: transport failures and
;; unusable save responses retry with backoff, everything else stays
;; terminal. Note the wrapped shape: `persistence-failed` records the
;; original cause under `:cause-type` with `:type :persistence`.
(t/deftest transient-error-classification
  (t/is (dps/transient-error? {:type :network}))
  (t/is (dps/transient-error? {:type :offline}))
  (t/is (dps/transient-error? {:type :bad-gateway}))
  (t/is (dps/transient-error? {:type :service-unavailable}))
  (t/is (dps/transient-error? {:type :persistence :cause-type :network}))
  (t/is (dps/transient-error? {:type :persistence :cause-type :offline}))
  (t/is (dps/transient-error? {:type :internal :cause-type :bad-gateway}))
  (t/is (dps/transient-error? {:type :persistence :cause-type :service-unavailable}))
  ;; The wrapped shape stays transient with an explicit non-retry code too:
  ;; the cause-type carries the transport verdict, not the wrapper's code.
  (t/is (dps/transient-error? {:type :persistence :cause-type :service-unavailable :code :save-failed}))
  (t/is (dps/transient-error? {:type :persistence :cause-type :bad-gateway :code :save-failed}))
  (t/is (dps/transient-error? {:type :persistence :code :invalid-save-response}))
  (t/is (not (dps/transient-error? {:type :authentication})))
  (t/is (not (dps/transient-error? {:type :validation})))
  (t/is (not (dps/transient-error? {:type :internal})))
  (t/is (not (dps/transient-error? {:type :persistence :cause-type :authentication})))
  (t/is (not (dps/transient-error? {:type :persistence :code :missing-commit})))
  (t/is (not (dps/transient-error? {:type :persistence :code :save-permission-denied})))
  (t/is (not (dps/transient-error? {}))))

;; A busy backend refused or rolled back the save, so it is safe to resend:
;; a rate or concurrency limit, or a database timeout. Any other server
;; error stays terminal.
(t/deftest busy-server-classification
  (t/is (dps/transient-error? {:type :rate-limit}))
  (t/is (dps/transient-error? {:type :persistence :cause-type :rate-limit :code :rate-limited}))
  (t/is (dps/transient-error? {:type :server-error :code :statement-timeout}))
  (t/is (dps/transient-error? {:type :persistence :cause-type :server-error :code :statement-timeout}))
  (t/is (dps/transient-error? {:type :persistence :cause-type :server-error :code :idle-in-transaction-timeout}))
  (t/is (not (dps/transient-error? {:type :server-error})))
  (t/is (not (dps/transient-error? {:type :persistence :cause-type :server-error :code :unhandled})))
  (t/is (not (dps/transient-error? {:type :persistence :cause-type :validation :code :statement-timeout}))))

;; The transient set is owned by `repo/retryable-types`: every transport
;; type retryable at the HTTP layer must also be transient for the save
;; pipeline, in both the direct and the wrapped (`persistence-failed`)
;; positions. Proves: the two classifications cannot drift apart.
(t/deftest transient-classification-follows-repo-retryable-types
  (doseq [transport-type rp/retryable-types]
    (t/testing (str "transport type " transport-type " is transient in both positions")
      (t/is (dps/transient-error? {:type transport-type}))
      (t/is (dps/transient-error? {:type :persistence :cause-type transport-type})))))

;; Scenario: a save fails transiently and the episode parks on its backoff
;; timer. A waiter started mid-episode must not resolve on the `:retrying`
;; transition — only the terminal save releases it. Proves: `:retrying` is
;; non-terminal for waiters.
(t/deftest waiter-release-rule
  ;; The waiter release rule is pure: only a failed save or a settled
  ;; (`nil` / `:saved`) empty queue releases waiters. In particular, the
  ;; `:retrying` episode — queue non-empty, status non-terminal — never
  ;; does. Proves: `:retrying` is non-terminal for waiters, a document of
  ;; intent over the `wait-persisted-or-error` filter.
  ;;
  ;; Note: this intentionally avoids scripting the global store atom — it
  ;; is shared with the whole suite, so any test reading it observes
  ;; other namespaces' leftovers depending on run order.
  (t/is (dps/terminal-status? {:status :error :queue [1]}))
  (t/is (dps/terminal-status? {:status :saved :queue []}))
  (t/is (dps/terminal-status? {:status nil :queue []}))
  (t/is (dps/terminal-status? {:status nil :queue nil}))
  (t/is (not (dps/terminal-status? {:status :retrying :queue [1]})))
  (t/is (not (dps/terminal-status? {:status :saving :queue [1]})))
  (t/is (not (dps/terminal-status? {:status :pending :queue [1]})))
  (t/is (not (dps/terminal-status? {:status :saved :queue [1]})))
  (t/is (not (dps/terminal-status? {:status :saved :queue [] :buffer [{:id 1}]}))
        "commits still buffered keep the waiters waiting")
  (t/is (dps/terminal-status? {:status :error :queue [] :buffer [{:id 1}]})))

;; Scenario: the queue references a commit id with no matching commit
;; (plus a dangling run id) when persistence initializes. It must error
;; instead of silently skipping the unknown entry, keeping it queued and
;; sending nothing. Proves: dangling queue entries fail loudly, never skip.
(t/deftest ^:async missing-commit-is-an-error-instead-of-skipping-changes
  (await
   (with-persistence
     (^:async fn [{:keys [requests store]}]
       (let [id (uuid/next)]
         (ptk/emit! store
                    #(assoc % :persistence {:queue (conj #queue [] id)
                                            :index {} :run-id (uuid/next)
                                            :status :saving})
                    (dps/initialize-persistence))
         (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                      "dangling commit errors instead of skipping"))
         (t/is (= :error (get-in @store [:persistence :status])))
         (t/is (= [id] (vec (get-in @store [:persistence :queue]))))
         (t/is (empty? @requests)))))))

;; Scenario: a valid but unsent commit sits queued with a dangling run id
;; when persistence initializes. It is sent exactly once and, once answered,
;; the file saves with an empty queue. Proves: unsent commits survive a
;; stale runner — neither stuck nor duplicated.
(t/deftest ^:async initialization-recovers-an-unsent-commit-with-a-dangling-run-id
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [commit (pcm/queue-entry [@(local-commit file-id)])
             id     (:id commit)]
         (ptk/emit! store
                    #(assoc % :persistence {:queue (conj #queue [] id)
                                            :index {id commit} :run-id (uuid/next)
                                            :status :saving})
                    (dps/initialize-persistence))
         (await (async/wait-for #(= 1 (count @requests)) "dangling commit is sent" {:signal requests$}))
         (t/is (= 1 (count @requests)))
         (await (thp/answer! response answers (thp/save-response 0)))
         (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                  (empty? (get-in @store [:persistence :queue])))
                                      "recovered save lands"))
         (t/is (= :saved (get-in @store [:persistence :status])))
         (t/is (empty? (get-in @store [:persistence :queue]))))))))

(defn- check-active-request-not-resent
  "Sends a commit, interrupts the active request with `interrupt` and
  reinitializes persistence: the pending request must not be sent again."
  [interrupt]
  (with-persistence
    (^:async fn [{:keys [file-id response answers requests requests$ store]}]
      (apply ptk/emit! store (local-commit file-id) ::dps/force-persist interrupt)
      (ptk/emit! store (dps/initialize-persistence))
      (await (async/wait-for #(= 1 (count @requests)) "only the active request is sent" {:signal requests$}))
      (t/is (= 1 (count @requests)))
      (await (thp/answer! response answers (thp/save-response 0)))
      (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                               (empty? (get-in @store [:persistence :queue])))
                                   "active request completes"))
      (t/is (= :saved (get-in @store [:persistence :status])))
      (t/is (empty? (get-in @store [:persistence :queue]))))))

;; Variant: the interrupt is a reinitialization.
(t/deftest ^:async reinitializing-does-not-resend-an-active-request
  (await (check-active-request-not-resent [(dps/initialize-persistence)])))

;; Variant: the interrupt is a save error event.
(t/deftest ^:async save-error-does-not-resend-an-active-request
  (await (check-active-request-not-resent [(ptk/data-event ::dps/error)])))

;; Scenario: permission is lost mid-flight, so the save fails terminally.
;; Even if the permission comes back, recovery releases the undeliverable
;; edits instead of replaying them. The backend raises `:not-found` for a
;; lost edit permission, so a resend would only route the user to the
;; exception page. Proves: permission loss is treated as permanent, like
;; every other terminal failure.
(t/deftest ^:async permission-loss-is-released-not-resumed
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests store]}]
       (ptk/emit! store (local-commit file-id)
                  #(assoc-in % [:permissions :can-edit] false)
                  ::dps/force-persist)
       (await (async/wait-for-store store #(and (= :error (get-in @store [:persistence :status]))
                                                (= 1 (count (get-in @store [:persistence :queue]))))
                                    "permission loss fails the save"))
       ;; Permission comes back and a file is opened again.
       (ptk/emit! store #(assoc-in % [:permissions :can-edit] true)
                  (ptk/data-event :app.main.data.common/change-team-role))
       (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                (empty? (get-in @store [:persistence :queue])))
                                    "recovery releases the undeliverable edit"))
       (t/is (empty? @requests)
             "the undeliverable edit is never replayed, not even once the
              permission is back")
       (t/is (not= :error (get-in @store [:persistence :status]))
             "the editor is not left halted")))))

;; Scenario: a terminal failure is waiting, and persistence is re-initialized.
;; Initialization must not lift the halt: only opening a file does. Otherwise
;; the edits would be released the moment the workspace view mounts, instead
;; of when the user acts on them. Proves: the init/recovery split holds.
(t/deftest ^:async initialization-does-not-lift-a-halt
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response store]}]
       (ptk/emit! store (local-commit file-id) ::dps/force-persist)
       (.error response (ex-info "Validation failed" {:type :validation}))
       (await (async/wait-for-store store #(and (= :error (get-in @store [:persistence :status]))
                                                (= 1 (count (get-in @store [:persistence :queue]))))
                                    "the save fails terminally"))
       (ptk/emit! store (dps/initialize-persistence))
       (await (async/settle))
       (t/is (= :error (get-in @store [:persistence :status]))
             "initialization leaves the halt alone")
       (t/is (= 1 (count (get-in @store [:persistence :queue])))
             "and keeps the undeliverable edits queued until the user acts")))))

;; Scenario: the answer arrives but no runner is tracking the request
;; anymore. The acknowledged commit stays queued instead of being dropped;
;; on initialization it is settled as saved without resending. Proves: late
;; acknowledgments are neither lost nor replayed.
(t/deftest ^:async recovery-keeps-an-acknowledgment-received-without-a-runner
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests store]}]
       (ptk/emit! store (local-commit file-id) ::dps/force-persist
                  (ptk/data-event ::dps/error))
       (await (thp/answer! response answers (thp/save-response 0)))
       (await (async/wait-for-store store #(= 1 (count (get-in @store [:persistence :queue])))
                                    "acknowledged commit stays queued"))
       (t/is (= 1 (count (get-in @store [:persistence :queue]))))
       (ptk/emit! store (dps/initialize-persistence))
       (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                (empty? (get-in @store [:persistence :queue])))
                                    "recovery completes without resending"))
       (t/is (= 1 (count @requests)) "The acknowledged changes must not be sent again")
       (t/is (= :saved (get-in @store [:persistence :status])))
       (t/is (empty? (get-in @store [:persistence :queue])))))))

;; Scenario: a queued commit carries a request id but persistence has no
;; run id for it when initializing, so its outcome is unknown. It is sent
;; again under the same commit id and saves. Proves: an unknown outcome is
;; resent, since changes are idempotent.
(t/deftest ^:async recovery-sends-again-a-save-with-an-unknown-outcome
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [commit (assoc (pcm/queue-entry [@(local-commit file-id)]) ::dps/request-id (uuid/next))
             id     (:id commit)]
         (ptk/emit! store
                    #(assoc % :persistence {:queue (conj #queue [] id)
                                            :index {id commit} :status :saving})
                    (dps/initialize-persistence))
         (await (async/wait-for #(= 1 (count @requests)) "the commit is sent again" {:signal requests$}))
         (t/is (= [id] (mapv :commit-id (get-in @requests [0 1 :commits]))))
         (await (thp/answer! response answers (thp/save-response 0)))
         (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                  (empty? (get-in @store [:persistence :queue])))
                                      "the resent commit saves"))
         (t/is (= 1 (count @requests))))))))

;; Scenario: an edit is queued before persistence even initializes. On
;; initialization plus force-persist it is sent exactly once (still queued
;; until answered); once answered, the file saves. Proves: pre-init buffered
;; edits flush exactly once, without duplicating.
(t/deftest ^:async initialization-flushes-buffered-edits-without-duplicating-them
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (ptk/emit! store (local-commit file-id)
                  (dps/initialize-persistence)
                  ::dps/force-persist)
       ;; The predicate reads both the store and the request counter, so it
       ;; passes the merged signal; the wrapper only provides the store one.
       (await (async/wait-for #(and (= 1 (count @requests))
                                    (= 1 (count (get-in @store [:persistence :queue]))))
                              "buffered edit is sent once"
                              {:signal (rx/merge requests$ (ptk/input-stream store))}))
       (t/is (= 1 (count @requests)))
       (t/is (= 1 (count (get-in @store [:persistence :queue]))))
       (await (thp/answer! response answers (thp/save-response 0)))
       (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                    "buffered edit saves"))
       (t/is (= :saved (get-in @store [:persistence :status])))))))

;; Scenario: the transport answers synchronously (immediate observable).
;; The save completes, the queue empties, and no runner is left dangling.
;; Proves: synchronous transport responses settle cleanly.
(t/deftest ^:async synchronous-save-results-do-not-leave-a-dangling-runner
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (ptk/emit! store (local-commit file-id) ::dps/force-persist)
       (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                (empty? (get-in @store [:persistence :queue])))
                                    "synchronous save completes"))
       (t/is (= :saved (get-in @store [:persistence :status])))
       (t/is (empty? (get-in @store [:persistence :queue]))))
     (fn [_ _] (rx/of (thp/save-response 0))))))

;; Scenario: an edit is saved at once (force-persist right after it) and the
;; save lands before the pending status would be shown. Proves: the status
;; stays saved, with nothing left to save.
(t/deftest ^:async an-edit-saved-at-once-stays-saved
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (ptk/emit! store (local-commit file-id) ::dps/force-persist)
       (await (async/wait-for #(and (= :saved (get-in @store [:persistence :status]))
                                    (empty? (get-in @store [:persistence :queue])))
                              "the save lands"))
       ;; past the pause after which an edit shows as pending
       (await (js/Promise. (fn [resolve] (js/setTimeout resolve 300))))
       (t/is (= :saved (get-in @store [:persistence :status]))))
     (fn [_ _] (rx/of (thp/save-response 0))))))

;; Leave-page guard tests.

;; Scenario: an edit is buffered, then sent, then saved. The leave-page
;; guard turns on with the buffered edit, stays on while the save is in
;; flight, and turns off once it lands. Proves: unsaved edits always keep
;; the browser's leave-page warning on.
(t/deftest ^:async unsaved-edits-keep-the-leave-page-guard
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store tasks]}]
       (ptk/emit! store (local-commit file-id))
       (await (async/wait-for #(contains? @tasks :persistence)
                              "a buffered edit turns the guard on"))
       (ptk/emit! store ::dps/force-persist)
       (await (async/wait-for #(seq @requests) "the edit is sent" {:signal requests$}))
       (t/is (contains? @tasks :persistence) "the guard stays on while the save is in flight")
       (await (thp/answer! response answers (thp/save-response 0)))
       (await (async/wait-for #(not (contains? @tasks :persistence))
                              "the save turns the guard off"))
       (t/is (= :saved (get-in @store [:persistence :status])))))))

;; Scenario: a second edit arrives while the first is being saved, and the
;; first save lands while the second edit is still in the buffer. The queue
;; is empty at that point, yet the guard stays on until the second edit is
;; saved. Proves: edits waiting in the buffer keep the leave-page warning on.
(t/deftest ^:async edits-buffered-during-a-save-keep-the-leave-page-guard
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store tasks]}]
       (ptk/emit! store (local-commit file-id) ::dps/force-persist)
       (await (async/wait-for #(= 1 (count @requests)) "the first edit is sent" {:signal requests$}))
       (ptk/emit! store (local-commit file-id))
       (await (thp/answer! response answers (thp/save-response 0)))
       (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                    "the first save lands"))
       (await (async/settle))
       (t/is (contains? @tasks :persistence) "the buffered edit keeps the guard on")
       (ptk/emit! store ::dps/force-persist)
       (await (async/wait-for #(= 2 (count @requests)) "the buffered edit is sent" {:signal requests$}))
       (await (thp/answer! response answers (thp/save-response 1)))
       (await (async/wait-for #(not (contains? @tasks :persistence))
                              "the second save turns the guard off"))
       (t/is (empty? (get-in @store [:persistence :queue])))))))

;; Scenario: a save fails terminally, then recovery releases the edit. The
;; guard stays on while the failed edit is retained, and turns off once it
;; is released. Proves: a release that empties the queue also turns the
;; leave-page warning off.
(t/deftest ^:async releasing-a-failed-edit-turns-the-leave-page-guard-off
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store tasks]}]
       (ptk/emit! store (local-commit file-id)
                  #(assoc-in % [:permissions :can-edit] false)
                  ::dps/force-persist)
       (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                    "the save fails terminally"))
       (await (async/settle))
       (t/is (contains? @tasks :persistence) "the retained edit keeps the guard on")
       (ptk/emit! store
                  #(assoc-in % [:permissions :can-edit] true)
                  (ptk/data-event :app.main.data.common/change-team-role))
       (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                    "recovery releases the edit"))
       (await (async/wait-for #(not (contains? @tasks :persistence))
                              "the release turns the guard off"))
       (t/is (= :saved (get-in @store [:persistence :status])))))))

;; Scenario: an edit waits in the 3 s buffer and the user switches tabs or
;; windows. Proves: leaving sends the buffered edit at once, well before
;; the buffer would (the bounded `wait-for` gives up long before 3 s).
(t/deftest ^:async leaving-the-tab-sends-buffered-edits-at-once
  (let [leave-s (rx/subject)]
    (await
     (mock/with-mocks*
       {dps/leave-signals (fn [] leave-s)}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id requests requests$ store]}]
            (ptk/emit! store (local-commit file-id))
            (await (async/settle))
            (t/is (empty? @requests) "the edit waits in the buffer")
            (rx/push! leave-s :hidden)
            (await (async/wait-for #(= 1 (count @requests))
                                   "leaving sends the edit at once" {:signal requests$}))
            (t/is (= 1 (count @requests))))))))))

;; Scenario: nothing is buffered when the user leaves. Proves: a leave
;; signal alone sends nothing.
(t/deftest ^:async leaving-with-nothing-buffered-sends-nothing
  (let [leave-s (rx/subject)]
    (await
     (mock/with-mocks*
       {dps/leave-signals (fn [] leave-s)}
       (await
        (with-persistence
          (^:async fn [{:keys [requests store]}]
            (rx/push! leave-s :hidden)
            (await (async/settle))
            (t/is (empty? @requests))
            (t/is (nil? (get-in @store [:persistence :status]))))))))))

(defn- wait-files-saved
  "Emits into `store` an event that runs `force-persist-files-and-wait` for
  `file-ids` and then flips `done`."
  [store file-ids timeout-ms done]
  (ptk/emit! store
             (ptk/reify ::wait-files-saved
               ptk/WatchEvent
               (watch [_ _ _]
                 (rx/concat
                  (dps/force-persist-files-and-wait file-ids timeout-ms)
                  (rx/of (ptk/reify ::files-saved
                           ptk/EffectEvent
                           (effect [_ _ _] (reset! done true)))))))))

;; Scenario: an edit waits in the buffer when an export asks for its file
;; to be saved. Proves: the wait sends the edit and only ends once the save
;; lands.
(t/deftest ^:async waiting-for-a-file-sends-and-waits-for-its-edits
  (let [done (atom false)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id response answers requests requests$ store]}]
         (await
          (mock/with-mocks*
            {refs/persistence (l/derived :persistence store)}
            (ptk/emit! store (local-commit file-id))
            (wait-files-saved store #{file-id} 60000 done)
            (await (async/wait-for #(= 1 (count @requests)) "the edit is sent at once" {:signal requests$}))
            (await (async/settle))
            (t/is (false? @done) "the wait holds while the save is in flight")
            (await (thp/answer! response answers (thp/save-response 0)))
            (await (async/wait-for #(true? @done) "the landed save ends the wait"))
            (t/is (not (dps/unsaved-changes? @store #{file-id}))))))))))

;; Scenario: a save of one file hangs while another file is exported.
;; Proves: the wait only covers the exported files.
(t/deftest ^:async waiting-for-a-file-ignores-other-files
  (let [done (atom false)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {refs/persistence (l/derived :persistence store)}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @requests)) "the other file's save hangs" {:signal requests$}))
            (wait-files-saved store #{(uuid/next)} 60000 done)
            (await (async/wait-for #(true? @done) "the wait ends at once")))))))))

;; Scenario: the file's save hangs past the wait. Proves: the wait gives up
;; without raising, and the file still reports unsaved changes.
(t/deftest ^:async waiting-for-a-file-gives-up-after-the-timeout
  (let [done (atom false)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (await
          (mock/with-mocks*
            {refs/persistence (l/derived :persistence store)}
            (ptk/emit! store (local-commit file-id))
            (wait-files-saved store #{file-id} 1 done)
            (await (async/wait-for #(true? @done) "the wait times out"))
            (t/is (= 1 (count @requests)))
            (t/is (dps/unsaved-changes? @store #{file-id})))))))))

(defn- save-failed-events
  "Starts collecting the `save-failed` audit events that `store` processes."
  [store]
  (let [events (atom [])]
    (->> (ptk/input-stream store)
         (rx/filter #(= ::ev/event (ptk/type %)))
         (rx/map deref)
         (rx/filter #(= "save-failed" (::ev/name %)))
         (rx/subs! #(swap! events conj %)))
    events))

;; Scenario: the backend rejects a save as invalid data. Proves: the user's
;; failure toast comes with one `save-failed` audit event that records why.
(t/deftest ^:async a-failed-save-emits-one-save-failed-event
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (let [events (save-failed-events store)]
         (ptk/emit! store (local-commit file-id) ::dps/force-persist)
         (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                      "the save fails"))
         (await (async/wait-for #(seq @events) "the event is emitted"))
         (await (async/settle))
         (t/is (= 1 (count @events)))
         (t/is (= {:cause-type :validation
                   :code :referential-integrity
                   :file-id file-id
                   :error-codes [:missing-slot :parent-not-found]
                   :retrying false
                   :queued-commits 1}
                  (select-keys (first @events)
                               [:cause-type :code :file-id :error-codes
                                :retrying :queued-commits])))))
     (fn [_ _]
       (rx/throw (ex-info "invalid" {:type :validation
                                     :code :referential-integrity
                                     :details [{:code :parent-not-found}
                                               {:code :missing-slot}
                                               {:code :parent-not-found}]}))))))

;; Scenario: the server keeps the valid commits of a save and rejects one
;; as invalid data. Proves: the undone commit is counted as a failed save,
;; with its file and validation codes, while the queue keeps going.
(t/deftest ^:async a-rejected-commit-emits-a-save-failed-event
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [events   (save-failed-events store)
             page-id  (uuid/next)
             shape-id (uuid/next)
             commit   (thp/rename-commit file-id page-id shape-id "A" "B")]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "B")))
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the rename is sent" {:signal requests$}))
         (await (thp/answer! response answers
                             (assoc-in (thp/rejection (:id @commit))
                                       [:rejected :error :details]
                                       [{:code :missing-slot}])))
         (await (async/wait-for #(seq @events) "the event is emitted"))
         (await (async/settle))
         (t/is (= 1 (count @events)))
         (t/is (= {:cause-type :validation
                   :code :referential-integrity
                   :file-id file-id
                   :error-codes [:missing-slot]
                   :retrying false
                   :rejected-commits 1}
                  (select-keys (first @events)
                               [:cause-type :code :file-id :error-codes
                                :retrying :rejected-commits])))
         (t/is (not= :error (get-in @store [:persistence :status]))))))))

;; Buffered commits.

;; Scenario: an edit waits in the buffer for the next flush, then a flush
;; moves it to the queue. Proves: buffered edits are visible in the store
;; until they are queued, so a rollback can reach them.
(t/deftest ^:async buffered-commits-stay-in-the-store-until-queued
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [commit (local-commit file-id)]
         (ptk/emit! store commit)
         (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                      "the edit is buffered"))
         (t/is (= [(:id @commit)] (mapv :id (get-in @store [:persistence :buffer]))))
         (t/is (empty? (get-in @store [:persistence :queue])))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "the flush sends the edit" {:signal requests$}))
         (t/is (empty? (get-in @store [:persistence :buffer])))
         (t/is (= [(:id @commit)]
                  (->> (get-in @store [:persistence :queue])
                       (mapcat #(get-in @store [:persistence :index % :commits]))
                       (mapv :id))))
         (await (thp/answer! response answers (thp/save-response 0)))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the save lands")))))))

;; Scenario: an edit waits in the buffer when another user's change to the
;; same attribute arrives. The server will apply the remote change first and
;; the buffered edit after it, so the local file must end the same way.
;; Proves: a remote commit is applied under buffered edits too.
(t/deftest ^:async a-remote-commit-goes-under-buffered-edits
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             local    (thp/rename-commit file-id page-id shape-id "Original" "Local")]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Local")))
         (ptk/emit! store local)
         (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                      "the local edit is buffered"))
         (ptk/emit! store (thp/remote-commit file-id 1 [(thp/rename page-id shape-id "Remote")]))
         (await (async/settle))
         (t/is (= "Local" (thp/shape-name store file-id page-id shape-id))))))))

;; Scenario: a library edit waits to be saved when a peer's change to this
;; file arrives, and both files have a shape with the same id. Proves: a
;; remote commit goes under the pending commits of its own file only.
(t/deftest ^:async a-remote-commit-ignores-the-pending-commits-of-other-files
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (let [lib-id   (uuid/next)
             page-id  (uuid/next)
             shape-id (uuid/next)]
         (ptk/emit! store (thp/open-file-with-library file-id lib-id page-id
                                                      (thp/file-data page-id shape-id "A")
                                                      (thp/file-data page-id shape-id "Y")))
         (ptk/emit! store (thp/rename-commit lib-id page-id shape-id "X" "Y"))
         (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                      "the library edit is buffered"))
         (ptk/emit! store (thp/remote-commit file-id 1 [(thp/set-attr page-id shape-id :opacity 0.3)]))
         (await (async/settle))
         (t/is (= 0.3 (thp/shape-attr store file-id page-id shape-id :opacity)))
         (t/is (= "A" (thp/shape-name store file-id page-id shape-id))
               "the library edit is not replayed on this file"))))))

;; Scenario: an old tab still sends the frontend-only :validate-shapes change
;; inside a peer commit, and the local file is in a state that validation
;; would reject. Proves: a remote replay does not run the validation, so the
;; remote change is applied instead of dropped.
(t/deftest ^:async a-remote-commit-does-not-replay-validate-shapes
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             ;; The root lists a child that does not exist, so validating it
             ;; reports :child-not-found.
             broken   (update-in (thp/file-data page-id shape-id "Original")
                                 [:pages-index page-id :objects uuid/zero :shapes]
                                 conj (uuid/next))
             validate {:type :validate-shapes
                       :page-id page-id
                       :shape-ids [uuid/zero]
                       :context "remote"}]
         (ptk/emit! store (thp/open-file file-id page-id broken))
         (ptk/emit! store
                    (dwn/handle-file-change
                     {:type :file-change :file-id file-id :revn 1 :vern 0
                      :session-id (uuid/next) :profile-id (uuid/next)
                      :revision-ids [(uuid/next)]
                      :changes [(thp/rename page-id shape-id "Remote") validate]}))
         (await (async/wait-for-store store #(= 1 (get-in @store [:files file-id :revn]))
                                      "the peer revision lands"))
         (t/is (= "Remote" (thp/shape-name store file-id page-id shape-id))))))))

;; Changes the server stored before a save.

(def ^:private repair-session-id
  #uuid "a11c0de5-0000-4000-8000-000000000001")

(defn- add-child-commit
  "A local commit of `file-id` that adds `shape` as the last child of the
  root of `page-id`."
  [file-id page-id {:keys [id] :as shape}]
  (ptk/data-event ::dch/commit
                  {:id (uuid/next)
                   :file-id file-id
                   :file-revn 0
                   :base-revn 0
                   :file-vern 0
                   :source :local
                   :features #{}
                   :undo-group (uuid/next)
                   :redo-changes [{:type :add-obj :id id :page-id page-id
                                   :parent-id uuid/zero :frame-id uuid/zero :obj shape}]
                   :undo-changes [{:type :del-obj :id id :page-id page-id}]}))

(defn- set-root-children
  "A change that sets the children of the root of `page-id`."
  [page-id ids]
  {:type :mod-obj :id uuid/zero :page-id page-id
   :operations [{:type :set :attr :shapes :val ids}]})

(defn- revision-row
  "A revision and its changes, as delivered by a GET or WebSocket."
  [file-id revn session-id changes]
  {:id (uuid/next) :file-id file-id :revn revn :session-id session-id :changes changes})

(defn- root-children
  [store file-id page-id]
  (thp/shape-attr store file-id page-id uuid/zero :shapes))

(defn- file-message
  [file-id peer row]
  (-> row
      (dissoc :id)
      (assoc :type :file-change :file-id file-id :vern 0
             :profile-id peer :session-id peer :revision-ids [(:id row)])))

(defn- open-catch-up-file
  ([store file-id load-id page-id data]
   (open-catch-up-file store file-id load-id page-id data 5))
  ([store file-id load-id page-id data revn]
   (let [file (with-meta {:id file-id :vern 0 :revn revn :data data}
                {::dps/fresh-file-read true})]
     (ptk/emit! store #(-> %
                           (assoc :workspace-load-id load-id :current-page-id page-id)
                           (assoc-in [:files file-id] file)
                           (dps/file-base-loaded file))))))

(defn- ^:async check-legacy-shape-catch-up
  [format renderer?]
  (let [file-id   (uuid/next)
        load-id   (uuid/next)
        page-id   (uuid/next)
        shape-id  (uuid/next)
        row-id    (uuid/next)
        path      [:data :pages-index page-id :objects shape-id]
        data      (with-redefs [cts/wasm-enabled? false]
                    (thp/file-data page-id shape-id "Historical rectangle"))
        old-shape (-> (into {} (get-in data (rest path)))
                      (update :selrect #(into {} %)))
        data      (assoc-in data (rest path) old-shape)
        ;; The server always emits a Shape, regardless of the local renderer.
        changes   (with-redefs [cts/wasm-enabled? false]
                    (fmg/emit-migration data "legacy-25"))
        expected  (:value (first changes))
        file      (with-meta {:id file-id :revn 5 :vern 0 :version fmg/version
                              :features #{"fdata/shape-data-type"}
                              :migrations (vec fmg/available-migrations) :data data}
                    {::dps/fresh-file-read true})
        reply     {:head 6 :through 6 :vern 0
                   :rows [{:id row-id :revn 6 :origin :system :changes changes}]}
        store     (ptk/store {:state (dps/file-base-loaded
                                      {:files {file-id file} :current-file-id file-id
                                       :current-page-id page-id :workspace-load-id load-id
                                       :features (if renderer? #{"render-wasm/v1"} #{})}
                                      file)
                              :on-error #(t/is false (str %))})
        requests  (atom [])
        rendered  (atom [])]
    (t/is (not (cts/shape? old-shape)))
    (t/is (not (grc/rect? (:selrect old-shape))))
    (t/is (= [[:patch-entry :replace]] (mapv (juxt :type :op) changes)))
    (t/is (cts/shape? expected))
    (t/is (grc/rect? (:selrect expected)))
    (await
     (mock/with-mocks*
       {cf/public-uri         (u/uri "https://example.test/")
        cf/flags              #{:file-catch-up}
        cts/wasm-enabled?     renderer?
        cts/wasm-create-shape wasm.shape/create-shape
        wasm.api/initialized? (constantly renderer?)
        wasm.api/process-objects (mock/stub (fn [shapes _] (swap! rendered into shapes)))
        wasm.api/request-render mock/noop
        mw/ask!               (mock/stub (fn [_] (rx/empty)))}
       (let [fetch (http-mock/install-fetch-mock!
                    (fn [url ^js opts]
                      (let [path    (.-pathname (js/URL. url))
                            headers (js/Headers. (.-headers opts))]
                        (swap! requests conj [path (.get headers "accept")])
                        (js/Promise.resolve
                         (if (= format :json)
                           (js/Response.
                            (json/encode (assoc-in reply [:rows 0 :changes] (changes-json/encode-changes changes))
                                         :key-fn json/write-camel-key)
                            #js {:status 200 :headers #js {"content-type" "application/json; charset=utf-8"}})
                           (http-mock/make-transit-response reply))))))]
         (try
           (ptk/emit! store (dps/request-catch-up file-id load-id {:minimum 6}))
           (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn]))
                                        "the catch-up reply installs its exact row"))
           (when renderer?
             (await (async/wait-for #(seq @rendered) "the installed replacement reaches the renderer")))
           (let [result (get-in @store (into [:files file-id] path))
                 model  (if renderer? (wasm.shape/create-shape (into {} expected)) expected)]
             (t/is (= (into {} model) (into {} result)))
             (t/is (cts/shape? result))
             (t/is (grc/rect? (:selrect result)))
             (t/is (= renderer? (instance? wasm.shape/ShapeProxy result)))
             (when renderer?
               (t/is (= [result] @rendered))))
           (t/is (= row-id (get-in @store [:persistence :file-order file-id :seen 6])))
           (t/is (nil? (:workspace-undo @store)))
           (t/is (empty? (get-in @store [:persistence :queue])))
           (t/is (= [["/api/main/methods/get-file-changes" "application/transit+json,text/event-stream,*/*"]]
                    @requests))
           (finally
             (rx/dispose! store)
             (http-mock/restore-fetch! fetch))))))))

(t/deftest ^:async catch-up-installs-a-shape-replacement-from-json
  (await (check-legacy-shape-catch-up :json false)))

(t/deftest ^:async catch-up-installs-a-shape-replacement-from-transit
  (await (check-legacy-shape-catch-up :transit false)))

(t/deftest ^:async catch-up-installs-a-shape-proxy-from-json
  (await (check-legacy-shape-catch-up :json true)))

(defn- move-siblings
  [page-id parent-id shape-id index]
  {:type :mov-objects :page-id page-id :parent-id parent-id
   :shapes [shape-id] :index index})

(defn- ^:async with-peer-move-save
  [{:keys [other-parent suffix buffer-only library? skip-first-peer]} f]
  (let [save   (rx/subject)
        read   (rx/subject)
        timers (atom {})]
    (await
     (mock/with-mocks*
       {cf/flags #{}
        rx/timer (mock/stub (fn [ms]
                              (let [timer (rx/subject)]
                                (swap! timers update ms (fnil conj []) timer)
                                timer)))}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$] :as fixture}]
            (let [consumer  file-id
                  file-id   (if library? (uuid/next) file-id)
                  page-id   (uuid/next)
                  [a b c d] (repeatedly 4 uuid/next)
                  other-id  (uuid/next)
                  [e g]     (repeatedly 2 uuid/next)
                  rect      #(cts/setup-shape {:id % :type :rect :parent-id uuid/zero :frame-id uuid/zero})
                  data      (reduce (fn [data id]
                                      (thp/add-shape data page-id (rect id)))
                                    (thp/file-data page-id a "A") [b c d])
                  data      (if other-parent
                              (-> data
                                  (update :pages conj other-id)
                                  (assoc-in [:pages-index other-id]
                                            (get-in (thp/add-shape (thp/file-data other-id e "E") other-id (rect g))
                                                    [:pages-index other-id])))
                              data)
                  move      (partial move-siblings page-id uuid/zero)
                  local     [(move a 4)]
                  peer      (uuid/next)
                  row-6     (revision-row file-id 6 peer [(if other-parent
                                                            (move-siblings other-id uuid/zero g 0)
                                                            (move b 0))])
                  row-7     (revision-row file-id 7 peer [(move c 1)])
                  remote    (fn [row]
                              (let [message (file-message file-id peer row)]
                                (ptk/emit! store
                                           (if library?
                                             (dwn/handle-library-change
                                              (-> message
                                                  (dissoc :revision-ids)
                                                  (assoc :type :library-change :modified-at (ct/now))))
                                             (dwn/handle-file-change message)))))
                  answer    (assoc (thp/save-response 7) :recovery (thp/recovery :wait 5 [row-6 row-7]))
                  edit      (dch/commit {:file-id file-id :file-revn 5 :base-revn 5 :file-vern 0
                                         :redo-changes local :undo-changes [(move a 0)]})
                  rejected  (when suffix (thp/rename-commit file-id page-id a "A" "Rejected"))
                  after-first (cpc/process-changes data (:changes row-6) false)
                  server    (cpc/process-changes after-first (:changes row-7) false)
                  stored    (cpc/process-changes server local false)]
              (open-catch-up-file store file-id (uuid/next) page-id data)
              (when library?
                (ptk/emit! store #(assoc-in % [:files file-id :library-of] consumer)))
              (ptk/emit! store edit)
              (when rejected (ptk/emit! store rejected))
              (if buffer-only
                (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                             "the move is buffered"))
                (do
                  (ptk/emit! store ::dps/force-persist)
                  (await (async/wait-for #(seq @requests) "the move is sent" {:signal requests$}))
                  (t/is (= 5 (:revn (second (first @requests)))))))
              (when-not skip-first-peer
                (remote row-6)
                (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn]))
                                             "the first peer move applies")))
              (await (f (assoc fixture :file-id file-id :save save :read read :timers timers :page-id page-id
                               :ids [a b c d] :peer peer :move move :remote remote :row-7 row-7
                               :edit-id (:id @edit) :rejected-id (some-> rejected deref :id)
                               :stored stored :server server :answer answer
                               :after-first after-first :local local)))))
          (fn [cmd _]
            (->> (case cmd :update-file-v2 save :get-file read (rx/empty))
                 (rx/mapcat #(case %
                               ::failed-post (rx/throw (ex-info "The connection dropped" {:type :network}))
                               ::rate-limited-post (rx/throw (ex-info "Rate limited before writing" {:type :rate-limit}))
                               (rx/of %)))
                 (rx/take 1)
                 (rx/observe-on :asap)))))))))

(defn- ^:async wait-for-move-save
  [store]
  (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                               "the save leaves the queue")))

(defn- ^:async wait-for-move-read
  [{:keys [requests requests$]} n]
  (await (async/wait-for #(>= (count @requests) n) "the editor requests a fresh base" {:signal requests$}))
  (t/is (= :get-file (first (nth @requests (dec n) nil)))))

(t/deftest ^:async a-second-peer-move-does-not-reuse-stale-undo
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id ids requests remote row-7 save read stored answer]}]
       (let [[a b c d] ids]
         (remote row-7)
         (await (async/settle))
         (t/is (= [:update-file-v2] (mapv first @requests)) "do not read before the POST settles")
         (rx/push! save answer)
         (await (async/wait-for #(or (= :get-file (ffirst (rest @requests)))
                                     (empty? (get-in @store [:persistence :queue])))
                                "the save settles or asks for a fresh base"))
         (when (= :get-file (ffirst (rest @requests)))
           (t/is (= 6 (get-in @store [:persistence :file-order file-id :through]))
                 "the skipped move is not recorded as applied")
           (rx/push! read {:id file-id :vern 0 :revn 8 :data stored}))
         (await (wait-for-move-save store))
         (t/is (= [b c d a] (get-in stored [:pages-index page-id :objects uuid/zero :shapes])))
         (t/is (= [b c d a] (root-children store file-id page-id)))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests))))))))

(t/deftest ^:async a-library-move-converges-after-two-peer-moves-and-a-save
  (await
   (with-peer-move-save {:library? true}
     (^:async fn [{:keys [store file-id page-id requests remote row-7 save read stored answer]}]
       (remote row-7)
       (await (async/settle))
       (t/is (= [:update-file-v2] (mapv first @requests)))
       (rx/push! save answer)
       (await (async/wait-for #(or (= :get-file (ffirst (rest @requests)))
                                   (empty? (get-in @store [:persistence :queue])))
                              "the library save settles or asks for a fresh base"))
       (when (= :get-file (ffirst (rest @requests)))
         (rx/push! read {:id file-id :vern 0 :revn 8 :data stored}))
       (await (wait-for-move-save store))
       (t/is (= (get-in stored [:pages-index page-id :objects uuid/zero :shapes])
                (root-children store file-id page-id))
             "the settled editor order matches the order written by the server")
       (t/is (= 1 (count (filter (comp #{:update-file-v2} first) @requests)))
             "the confirmed move is not resent")))))

(t/deftest ^:async a-rejected-library-move-recovers-the-peer-order
  (await
   (with-peer-move-save {:library? true}
     (^:async fn [{:keys [store file-id page-id remote row-7 save read server answer edit-id] :as fixture}]
       (remote row-7)
       (await (async/settle))
       (rx/push! save (assoc (thp/rejection edit-id) :revn 7 :recovery (:recovery answer)))
       (await (wait-for-move-read fixture 2))
       (rx/push! read {:id file-id :vern 0 :revn 7 :data server})
       (await (wait-for-move-save store))
       (t/is (= (get-in server [:pages-index page-id :objects uuid/zero :shapes])
                (root-children store file-id page-id))
             "the rejected move does not change the recovered order")))))

(t/deftest ^:async a-library-restore-wakes-an-accepted-save-waiting-for-a-predecessor
  (await
   (with-peer-move-save {:library? true :skip-first-peer true}
     (^:async fn [{:keys [store file-id page-id requests save read server answer timers] :as fixture}]
       (let [team-id (uuid/next)]
         (ptk/emit! store #(assoc % :current-team-id team-id))
         (rx/push! save answer)
         (await (async/wait-for #(seq (get @timers @#'dps/unseen-changes-timeout-ms))
                                "the accepted save waits for a predecessor"))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (ptk/emit! store (dwn/handle-library-restored
                           {:topic team-id :file-id file-id :revn 9 :vern 1}))
         (await (wait-for-move-read fixture 2))
         (rx/push! read {:id file-id :vern 1 :revn 9 :data server})
         (await (wait-for-move-save store))
         (t/is (= 1 (get-in @store [:files file-id :vern])))
         (t/is (= (get-in server [:pages-index page-id :objects uuid/zero :shapes])
                  (root-children store file-id page-id))
               "the accepted edit on the old base does not replay over the restored data")
         (t/is (= 1 (count (filter (comp #{:update-file-v2} first) @requests)))))))))

(t/deftest ^:async an-unsafe-peer-rebase-wakes-a-waiting-save
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id ids requests remote row-7 save read answer timers] :as fixture}]
       (let [[a b c d] ids]
         (rx/push! save answer)
         (await (async/wait-for #(seq (get @timers @#'dps/unseen-changes-timeout-ms))
                                "the save waits for its last predecessor"))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (let [row-7 (assoc row-7 :changes [{:type :mod-page :id page-id :name "Peer page"}])
               stored (-> (:after-first fixture)
                          (cpc/process-changes (:changes row-7) false)
                          (cpc/process-changes (:local fixture) false))]
           (remote row-7)
           (await (wait-for-move-read fixture 2))
           (t/is (= 6 (get-in @store [:persistence :file-order file-id :through])))
           (rx/push! read {:id file-id :vern 0 :revn 8 :data stored})
           (await (wait-for-move-save store))
           (t/is (= [b c d a] (root-children store file-id page-id)))
           (t/is (= "Peer page" (get-in @store [:files file-id :data :pages-index page-id :name])))
           (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))))))

(t/deftest ^:async a-peer-move-under-another-parent-does-not-invalidate-the-undo
  (await
   (with-peer-move-save {:other-parent true}
     (^:async fn [{:keys [store file-id page-id ids requests remote row-7 save answer]}]
       (let [[a b c d] ids]
         (remote row-7)
         (rx/push! save answer)
         (await (wait-for-move-save store))
         (t/is (= [c b d a] (root-children store file-id page-id)))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

(t/deftest ^:async a-stale-move-read-retry-keeps-the-newer-peer-order-and-buffered-edits
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id ids requests remote row-7 save read stored answer move] :as fixture}]
       (let [[a b c d] ids
             row-9 (revision-row file-id 9 (:peer fixture) [(move a 0)])
             fresh (cpc/process-changes stored (:changes row-9) false)]
         (remote row-7)
         (remote row-9)
         (ptk/emit! store (thp/rename-commit file-id page-id a "A" "Still pending"))
         (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                      "the later rename is buffered"))
         (rx/push! save answer)
         (await (wait-for-move-read fixture 2))
         (rx/push! read {:id file-id :vern 0 :revn 8 :data stored})
         (await (async/wait-for-store store #(false? (get-in @store [:persistence :reconciliations file-id :loading]))
                                      "a read below the observed revision fails without installing"))
         (t/is (= 6 (get-in @store [:files file-id :revn])))
         (ptk/emit! store (#'dps/reconcile-file file-id {:retry true}))
         (await (wait-for-move-read fixture 3))
         (rx/push! read {:id file-id :vern 0 :revn 9 :data fresh})
         (await (wait-for-move-save store))
         (t/is (= [a b c d] (root-children store file-id page-id))
               "replaying the confirmed move would move A to the end again")
         (t/is (= "Still pending" (thp/shape-name store file-id page-id a)))
         (t/is (= [:update-file-v2 :get-file :get-file] (mapv first @requests))))))))

(t/deftest ^:async a-stale-move-recovery-does-not-block-post-backoff
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id ids requests requests$ remote row-7 save read stored answer timers]
                   :as fixture}]
       (let [[a b c d] ids
             delay (first @#'dps/retry-delays-ms)]
         (remote row-7)
         (rx/push! save ::failed-post)
         (await (async/wait-for #(seq (get @timers delay)) "the POST is waiting for backoff"))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (rx/push! (peek (get @timers delay)) :tick)
         (await (async/wait-for #(= 2 (count @requests)) "the POST retries" {:signal requests$}))
         (t/is (= [:update-file-v2 :update-file-v2] (mapv first @requests)))
         (t/is (apply = (map (comp :commits second) @requests)))
         (rx/push! save (assoc answer :recovery (thp/recovery :wait 6 [row-7])))
         (await (wait-for-move-read fixture 3))
         (rx/push! read {:id file-id :vern 0 :revn 8 :data stored})
         (await (wait-for-move-save store))
         (t/is (= [b c d a] (root-children store file-id page-id)))
         (t/is (= [:update-file-v2 :update-file-v2 :get-file] (mapv first @requests))))))))

(defn- ^:async check-peer-move-admission-recovery
  [notice-first?]
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id ids requests requests$ remote row-7
                          save read server timers] :as fixture}]
       (let [[a b c d] ids
             delay     (first @#'dps/retry-delays-ms)
             commands  #(mapv first @requests)]
         (t/is (= 6 (get-in @store [:files file-id :revn])) "the first remote move applied")
         (when notice-first?
           (remote row-7)
           (await (async/settle))
           (t/is (= [:update-file-v2] (commands)) "the move waits for the in-flight save"))
         (rx/push! save ::rate-limited-post)
         (await (async/wait-for #(seq (get @timers delay)) "the admission rejection arms the backoff"))
         (when-not notice-first?
           (t/is (= [:update-file-v2] (commands)) "there is no read demand yet")
           (remote row-7))
         (await (wait-for-move-read fixture 2))
         (t/is (= "no-store" (-> @requests second second meta ::rp/cache)))
         (t/is (= 6 (get-in @store [:files file-id :revn])) "the second move did not reuse the stale inverse")
         (rx/push! (peek (get @timers delay)) :tick)
         (await (async/settle))
         (t/is (= [:update-file-v2 :get-file] (commands)) "the expired timer waits for the read")
         (rx/push! read {:id file-id :vern 0 :revn 7 :data server})
         (await (async/wait-for #(<= 3 (count @requests)) "the GET releases the existing retry"
                                {:signal requests$}))
         (let [[first-post _ retry] (mapv second @requests)]
           (t/is (= 7 (:revn retry)) "the retry sends from the installed base")
           (t/is (= (:commits first-post) (:commits retry)) "the retry preserves the moves and their IDs"))
         (t/is (= 1 (count (get @timers delay))) "the read does not restart the backoff")
         (t/is (seq (get-in @store [:persistence :queue])) "the GET does not acknowledge the edit")
         (rx/push! save (thp/save-response 7))
         (await (wait-for-move-save store))
         (t/is (= [b c d a] (root-children store file-id page-id)))
         (t/is (= [:update-file-v2 :get-file :update-file-v2] (commands))))))))

(t/deftest ^:async a-peer-move-after-an-admission-rejection-starts-the-recovery-read
  (await (check-peer-move-admission-recovery false)))

(t/deftest ^:async an-admission-rejection-after-a-peer-move-starts-the-recovery-read
  (await (check-peer-move-admission-recovery true)))

(t/deftest ^:async a-peer-move-after-an-admission-rejection-keeps-an-uncertain-save-deferred
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id ids requests requests$ remote row-7
                          save read stored answer timers] :as fixture}]
       (let [[a b c d]                ids
             [first-delay next-delay] @#'dps/retry-delays-ms
             commands                 #(mapv first @requests)]
         (rx/push! save ::failed-post)
         (await (async/wait-for #(seq (get @timers first-delay)) "the uncertain attempt arms the first backoff"))
         (rx/push! (peek (get @timers first-delay)) :tick)
         (await (async/wait-for #(<= 2 (count @requests)) "the POST retries" {:signal requests$}))
         (rx/push! save ::rate-limited-post)
         (await (async/wait-for #(seq (get @timers next-delay)) "the admission rejection arms the next backoff"))
         (remote row-7)
         (await (async/settle))
         (t/is (= [:update-file-v2 :update-file-v2] (commands))
               "the admission rejection cannot settle the first attempt")
         (rx/push! (peek (get @timers next-delay)) :tick)
         (await (async/wait-for #(<= 3 (count @requests)) "the deferred read does not block the retry"
                                {:signal requests$}))
         (t/is (= [:update-file-v2 :update-file-v2 :update-file-v2] (commands)))
         (t/is (apply = (map (comp :commits second) @requests)))
         (rx/push! save (assoc answer :recovery (thp/recovery :wait 6 [row-7])))
         (await (wait-for-move-read fixture 4))
         (rx/push! read {:id file-id :vern 0 :revn 8 :data stored})
         (await (wait-for-move-save store))
         (t/is (= [b c d a] (root-children store file-id page-id)))
         (t/is (= [:update-file-v2 :update-file-v2 :update-file-v2 :get-file] (commands))))))))

(defn- check-rejected-stale-move
  [partial?]
  (with-peer-move-save {:suffix partial?}
    (^:async fn [{:keys [store file-id page-id ids requests remote row-7 save read stored server answer
                         edit-id rejected-id move peer] :as fixture}]
      (let [[a b c d] ids
            revn     (if partial? 9 7)
            row-9    (revision-row file-id 9 peer [(move a 0)])
            rejected (:rejected (thp/rejection (or rejected-id edit-id)))
            answer   (cond-> (assoc answer :rejected rejected :recovery (assoc (:recovery answer) :mode :reload))
                       (not partial?) (assoc :written []))
            data     (if partial? (cpc/process-changes stored (:changes row-9) false) server)]
        (remote row-7)
        (when partial? (remote row-9))
        (rx/push! save answer)
        (await (wait-for-move-read fixture 2))
        (rx/push! read {:id file-id :vern 0 :revn revn :data data})
        (await (wait-for-move-save store))
        (t/is (= (if partial? [a b c d] [b c a d]) (root-children store file-id page-id)))
        (t/is (= "A" (thp/shape-name store file-id page-id a)))
        (t/is (= revn (get-in @store [:files file-id :revn])))
        (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))))

(t/deftest ^:async a-partial-rejection-does-not-replay-the-confirmed-prefix-or-rejected-suffix
  (await (check-rejected-stale-move true)))

(t/deftest ^:async a-rejected-stale-move-recovers-without-a-new-write
  (await (check-rejected-stale-move false)))

(defn- ^:async check-deferred-restore
  [rejected]
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id requests remote row-7 save read answer stored edit-id] :as fixture}]
       (let [notice (dwn/handle-file-restored {:type :file-restored :file-id file-id
                                               :vern 1 :revn 10 :label "Published"})
             result (if rejected
                      (assoc (thp/rejection edit-id) :revn 7 :recovery {:mode :reload})
                      answer)]
         ;; The restore may itself be the first notice after the move
         ;; invalidated the inverse, before any recovery demand exists.
         (when rejected (remote row-7))
         (ptk/emit! store notice)
         (await (async/settle))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (rx/push! save result)
         (await (wait-for-move-read fixture 2))
         (rx/push! read {:id file-id :vern 1 :revn 9 :data stored})
         (await (async/settle))
         (t/is (= 0 (get-in @store [:files file-id :vern])))
         (t/is (= [:update-file-v2 :get-file :get-file] (mapv first @requests)))
         (rx/push! read {:id file-id :vern 1 :revn 10 :data stored})
         (await (wait-for-move-save store))
         (ptk/emit! store notice)
         (rx/push! save answer)
         (await (async/settle))
         (t/is (= 10 (get-in @store [:files file-id :revn])))
         (t/is (= "Published" (get-in @store [::modal/modal :props :label])))
         (t/is (false? (get-in @store [::modal/modal :props :unsaved])))
         (t/is (= 3 (count @requests))))))))

(t/deftest ^:async a-restore-before-save-confirmation-keeps-its-details-and-floor
  (await (check-deferred-restore false)))

(t/deftest ^:async a-restore-before-save-rejection-keeps-its-details-and-floor
  (await (check-deferred-restore true)))

(t/deftest ^:async a-deferred-restore-survives-post-backoff-and-discards-the-old-buffer
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id ids requests requests$ remote row-7 save read stored answer timers]
                   :as fixture}]
       (let [delay   (first @#'dps/retry-delays-ms)
             pending (thp/rename-commit file-id page-id (first ids) "A" "Not saved")]
         (remote row-7)
         (ptk/emit! store (dwn/handle-file-restored {:type :file-restored :file-id file-id
                                                     :vern 1 :revn 9 :label "Restored"})
                    (dch/commit @pending))
         (rx/push! save ::failed-post)
         (await (async/wait-for #(seq (get @timers delay)) "the POST backs off"))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (rx/push! (peek (get @timers delay)) :tick)
         (await (async/wait-for #(= 2 (count @requests)) "the POST retries" {:signal requests$}))
         (rx/push! save (assoc answer :recovery (thp/recovery :wait 6 [row-7])))
         (await (wait-for-move-read fixture 3))
         (rx/push! read {:id file-id :vern 1 :revn 9 :data stored})
         (await (wait-for-move-save store))
         (t/is (= "Restored" (get-in @store [::modal/modal :props :label])))
         (t/is (true? (get-in @store [::modal/modal :props :unsaved])))
         (t/is (= "A" (thp/shape-name store file-id page-id (first ids))))
         (t/is (empty? (get-in @store [:persistence :buffer])))
         (t/is (= [:update-file-v2 :update-file-v2 :get-file] (mapv first @requests))))))))

(t/deftest ^:async a-stale-move-read-can-install-a-recognized-restore
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id requests remote row-7 save read answer stored ids move] :as fixture}]
       (let [[a b c d] ids
             restored (cpc/process-changes stored [(move d 0) (thp/rename page-id a "Restored")] false)
             pending  (dch/commit @(thp/rename-commit file-id page-id a "A" "Not saved"))
             notices  (atom [])
             sub      (->> (ptk/input-stream store)
                           (rx/filter (ptk/type? ::modal/show-modal))
                           (rx/map ev/-data)
                           (rx/filter #(= :file-restored (:name %)))
                           (rx/subs! #(swap! notices conj %)))]
         (try
           (remote row-7)
           (rx/push! save answer)
           (await (wait-for-move-read fixture 2))
           (ptk/emit! store pending)
           (await (async/wait-for-store store #(some (fn [commit] (= (:id @pending) (:id commit)))
                                                     (get-in @store [:persistence :buffer]))
                                        "the old-version rename is buffered"))
           (t/is (= "Not saved" (thp/shape-name store file-id page-id a)))
           (rx/push! read {:id file-id :vern 1 :revn 9 :data restored})
           (await (async/wait-for-store store #(= :file-restored (get-in @store [::modal/modal :type]))
                                        "the restore is announced"))
           (await (wait-for-move-save store))
           (await (async/settle))
           (t/is (= [1 9] ((juxt :vern :revn) (get-in @store [:files file-id]))))
           (t/is (= [d b c a] (root-children store file-id page-id)))
           (t/is (= "Restored" (thp/shape-name store file-id page-id a)))
           (t/is (empty? (get-in @store [:persistence :buffer])))
           (t/is (= 1 (count @notices)))
           (t/is (true? (get-in @store [::modal/modal :props :unsaved])))
           (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))
           (finally
             (rx/dispose! sub))))))))

(t/deftest ^:async a-stale-move-read-cannot-install-over-a-new-vern-in-the-same-opening
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id requests remote row-7 save read answer stored ids move] :as fixture}]
       (let [[a b c d] ids
             restored (cpc/process-changes stored [(move d 0) (thp/rename page-id a "New version")] false)]
         (remote row-7)
         (rx/push! save answer)
         (await (wait-for-move-read fixture 2))
         (let [opening (:workspace-load-id @store)
               token   (get-in @store [:persistence :reconciliations file-id :token])
               result  (async/observe (->> (ptk/input-stream store)
                                           (rx/filter (ptk/type? ::dps/reconciliation-result))
                                           (rx/take 1)))]
           ;; Leave the request in place so the version check, not the
           ;; opening or token check, rejects the old response.
           (ptk/emit! store #(assoc-in % [:files file-id] {:id file-id :vern 1 :revn 10 :data restored}))
           (t/is (some? token))
           (rx/push! read {:id file-id :vern 0 :revn 11 :data stored})
           (await result)
           (await (async/settle))
           (t/is (= opening (:workspace-load-id @store)))
           (t/is (= token (get-in @store [:persistence :reconciliations file-id :token])))
           (t/is (= [1 10] ((juxt :vern :revn) (get-in @store [:files file-id]))))
           (t/is (= [d b c a] (root-children store file-id page-id)))
           (t/is (= "New version" (thp/shape-name store file-id page-id a)))
           (t/is (nil? (::modal/modal @store)))
           (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))))))

(t/deftest ^:async a-stale-move-read-cannot-install-into-a-new-opening
  (await
   (with-peer-move-save {}
     (^:async fn [{:keys [store file-id page-id ids requests remote row-7 save read answer stored] :as fixture}]
       (let [[a b c d] ids
             fresh (assoc-in stored [:pages-index page-id :objects uuid/zero :shapes] ids)]
         (remote row-7)
         (rx/push! save answer)
         (await (wait-for-move-read fixture 2))
         ;; Trigger the close of the old view without starting shell requests.
         (ptk/emit! store (ptk/data-event ::dw/initialize-workspace))
         (open-catch-up-file store file-id (uuid/next) page-id fresh 10)
         (rx/push! read {:id file-id :vern 0 :revn 8 :data stored})
         (await (wait-for-move-save store))
         (await (async/settle))
         (t/is (= [a b c d] (root-children store file-id page-id)))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests))))))))

(t/deftest ^:async a-buffered-move-recovers-without-waiting-for-an-unsent-post
  (await
   (with-peer-move-save {:buffer-only true}
     (^:async fn [{:keys [store file-id page-id ids requests remote row-7 read server] :as fixture}]
       (let [[a b c d] ids]
         (remote row-7)
         (await (wait-for-move-read fixture 1))
         (rx/push! read {:id file-id :vern 0 :revn 7 :data server})
         (await (async/wait-for-store store #(= 7 (get-in @store [:files file-id :revn]))
                                      "the read installs and reapplies the buffered move"))
         (t/is (= [b c d a] (root-children store file-id page-id)))
         (t/is (= 1 (count (get-in @store [:persistence :buffer]))))
         (t/is (= [:get-file] (mapv first @requests))))))))

(t/deftest ^:async an-ordinary-save-without-a-gap-preserves-the-base-for-reconnect
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id  (uuid/next)
             page-id  (uuid/next)
             shape-id (uuid/next)
             edit     (thp/rename-commit file-id page-id shape-id "Original" "Optimistic")]
         (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Original"))
         (ptk/emit! store (dch/commit @edit) ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
         (t/is (= "Optimistic" (thp/shape-name store file-id page-id shape-id)))
         (rx/push! response (thp/save-response 5))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the acknowledgement settles the save"))
         (t/is (= 6 (get-in @store [:files file-id :revn])))
         (t/is (= "Optimistic" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
         (await (async/wait-for #(= 2 (count @requests)) "reconnect requests only the missing revisions"
                                {:signal requests$}))
         (t/is (= [:get-file-changes {:file-id file-id :vern 0 :since 6}] (peek @requests)))
         (rx/push! response {:vern 0 :head 7 :through 7
                             :rows [(revision-row file-id 7 repair-session-id
                                                  [(thp/rename page-id shape-id "Caught up")])]})
         (await (async/wait-for-store store #(= 7 (get-in @store [:files file-id :revn]))
                                      "the incremental result installs"))
         (t/is (= "Caught up" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [:update-file-v2 :get-file-changes] (mapv first @requests))))))))

(defn- ^:async check-save-after-migration
  [notified]
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id  (uuid/next)
             page-id  (uuid/next)
             shape-id (uuid/next)
             edit     (thp/rename-commit file-id page-id shape-id "Original" "Saved")]
         (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Original"))
         (ptk/emit! store (dch/commit @edit) ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "the edit is sent" {:signal requests$}))
         (t/is (= 5 (:revn (second (first @requests)))))
         (when notified
           (ptk/emit! store (dps/reconcile-invalidated-file {:file-id file-id :vern 0 :revn 6} load-id))
           (await (async/settle)))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (rx/push! response (assoc (thp/save-response 6) :recovery {:mode :reload}))
         (await (async/wait-for #(= 2 (count @requests)) "the internal predecessor forces a read"
                                {:signal requests$}))
         (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
         (rx/push! response {:id file-id :vern 0 :revn 7 :data (thp/file-data page-id shape-id "Migrated")})
         (await (wait-for-move-save store))
         (t/is (= "Migrated" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests))))))))

(t/deftest ^:async a-migration-before-the-saved-edit-needs-a-full-read-not-another-post
  (await (check-save-after-migration false)))

(t/deftest ^:async a-migration-notice-waits-for-the-post-before-reading-the-saved-edit
  (await (check-save-after-migration true)))

(t/deftest ^:async reconnect-and-forward-gap-share-a-read
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id (uuid/next)
             page-id (uuid/next)
             shape-id (uuid/next)
             data (thp/file-data page-id shape-id "Original")
             rename (fn [revn name]
                      (revision-row file-id revn repair-session-id [(thp/rename page-id shape-id name)]))]
         (open-catch-up-file store file-id load-id page-id data)
         (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true})
                    (dps/request-catch-up file-id load-id {:minimum 7}))
         (await (async/wait-for #(seq @requests) "the incremental read starts" {:signal requests$}))
         (rx/push! response {:vern 0 :head 7 :through 7 :rows [(rename 6 "First") (rename 7 "Last")]})
         (await (async/wait-for-store store #(= 7 (get-in @store [:files file-id :revn])) "both rows install"))
         (t/is (= "Last" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [[:get-file-changes {:file-id file-id :vern 0 :since 5}]] @requests)))))))

(t/deftest ^:async two-ready-notices-on-different-connections-need-two-checks
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id  (uuid/next)
             page-id  (uuid/next)
             shape-id (uuid/next)
             row      (revision-row file-id 6 repair-session-id [(thp/rename page-id shape-id "Six")])]
         (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Five"))
         (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
         (await (async/wait-for #(= 1 (count @requests)) "the first ready starts a read" {:signal requests$}))
         (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
         (rx/push! response {:vern 0 :head 6 :through 6 :rows [row]})
         (await (async/wait-for #(= 2 (count @requests)) "the later ready is checked separately" {:signal requests$}))
         (t/is (= [5 6] (mapv (comp :since second) @requests)))
         (rx/push! response {:vern 0 :head 6 :through 6 :rows []})
         (await (async/wait-for-store store #(nil? (get-in @store [:persistence :catch-up]))
                                      "settle the second ready"))
         (t/is (= [:get-file-changes :get-file-changes] (mapv first @requests))))))))

(t/deftest ^:async a-terminal-incremental-error-releases-only-the-attempt-that-failed
  (let [reads      (vec (repeatedly 3 rx/subject))
        read-count (atom 0)
        errors     (atom [])
        denied     (ex-info "Challenge required" {:type :authorization :code :challenge-required})]
    (await
     (with-persistence
       (^:async fn [{:keys [store file-id requests requests$]}]
         (let [[first-load second-load page-id shape-id] (repeatedly 4 uuid/next)
               data (thp/file-data page-id shape-id "Five")
               row  (revision-row file-id 6 repair-session-id [(thp/rename page-id shape-id "Six")])]
           (open-catch-up-file store file-id first-load page-id data)
           (ptk/emit! store (dps/request-catch-up file-id first-load {:reconnected true}))
           (await (async/wait-for #(= 1 (count @requests)) "the first ready requests a range" {:signal requests$}))
           (rx/error! (first reads) denied)
           (await (async/wait-for #(seq @errors) "the authorization error reaches the normal handler"))
           (t/is (= [denied] @errors))
           (t/is (= [:get-file-changes] (mapv first @requests)) "no fallback or automatic retry")
           (t/is (nil? (get-in @store [:persistence :catch-up])))
           (ptk/emit! store (dps/request-catch-up file-id first-load {:reconnected true}))
           (await (async/wait-for #(= 2 (count @requests)) "a later ready can retry" {:signal requests$}))
           (open-catch-up-file store file-id second-load page-id data)
           (ptk/emit! store (dps/request-catch-up file-id second-load {:reconnected true}))
           (await (async/wait-for #(= 3 (count @requests)) "the new opening owns another read" {:signal requests$}))
           (rx/error! (second reads) denied)
           (await (async/settle))
           (t/is (= [denied] @errors))
           (rx/push! (peek reads) {:vern 0 :head 6 :through 6 :rows [row]})
           (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn]))
                                        "the stale error leaves the new attempt alive"))
           (t/is (= "Six" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= [:get-file-changes :get-file-changes :get-file-changes] (mapv first @requests)))))
       (fn [cmd _]
         (if (= :get-file-changes cmd)
           (rx/observe-on :async (get reads (dec (swap! read-count inc))))
           (rx/empty)))
       #(swap! errors conj %)))))

(t/deftest ^:async a-head-behind-retries-twice-then-reads-the-current-file-once
  (let [retry (rx/subject)]
    (await
     (mock/with-mocks*
       {rx/timer (mock/stub (fn [ms]
                              (if (some #{ms} @#'dps/catch-up-retry-delays-ms) retry (rx/subject))))}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$ response]}]
            (let [load-id  (uuid/next)
                  page-id  (uuid/next)
                  shape-id (uuid/next)
                  data     (thp/file-data page-id shape-id "Five")]
              (open-catch-up-file store file-id load-id page-id data)
              (ptk/emit! store (dps/request-catch-up file-id load-id {:minimum 7}))
              (await (async/wait-for #(= 1 (count @requests)) "the first range read starts" {:signal requests$}))
              (rx/push! response {:vern 0 :head 5 :through 5 :rows []})
              (await (async/settle))
              (rx/push! retry :first)
              (await (async/wait-for #(= 2 (count @requests)) "retry a head behind the demand" {:signal requests$}))
              (rx/push! response {:vern 0 :head 6 :status :unavailable :reason :head-behind})
              (await (async/settle))
              (rx/push! retry :second)
              (await (async/wait-for #(= 3 (count @requests)) "spend the final incremental retry" {:signal requests$}))
              (rx/push! response {:vern 0 :head 6 :status :unavailable :reason :head-behind})
              (await (async/wait-for #(= 4 (count @requests)) "fall back to the full file" {:signal requests$}))
              (t/is (= [:get-file-changes :get-file-changes :get-file-changes :get-file] (mapv first @requests)))
              (t/is (= 7 (get-in @store [:persistence :reconciliations file-id :minimum])))
              (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
              (rx/push! response {:id file-id :vern 0 :revn 7 :data data})
              (await (async/wait-for-store store #(= 7 (get-in @store [:files file-id :revn]))
                                           "the full read installs the current base"))))))))))

(t/deftest ^:async catch-up-does-not-install-after-the-file-reopens
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id (uuid/next)
             page-id (uuid/next)
             shape-id (uuid/next)]
         (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Previous opening"))
         (ptk/emit! store (dps/request-catch-up file-id load-id {:minimum 6}))
         (await (async/wait-for #(seq @requests) "the first opening's read starts" {:signal requests$}))
         (open-catch-up-file store file-id (uuid/next) page-id (thp/file-data page-id shape-id "New opening"))
         (rx/push! response {:vern 0 :head 6 :through 6
                             :rows [(revision-row file-id 6 repair-session-id
                                                  [(thp/rename page-id shape-id "Stale")])]})
         (await (async/settle))
         (t/is (= "New opening" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [:get-file-changes] (mapv first @requests))))))))

(t/deftest ^:async a-websocket-row-applied-during-catch-up-is-not-applied-twice
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id (uuid/next)
             page-id (uuid/next)
             shape-id (uuid/next)
             row-6  (revision-row file-id 6 repair-session-id [(thp/rename page-id shape-id "Six")])
             row-7  (revision-row file-id 7 repair-session-id [(thp/rename page-id shape-id "Seven")])]
         (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Five"))
         (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
         (await (async/wait-for #(seq @requests) "catch-up starts" {:signal requests$}))
         (ptk/emit! store (dps/apply-remote-message (file-message file-id repair-session-id row-6) nil))
         (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn])) "WebSocket installs six"))
         (rx/push! response {:vern 0 :head 7 :through 7 :rows [row-6 row-7]})
         (await (async/wait-for-store store #(= 7 (get-in @store [:files file-id :revn])) "catch-up installs seven"))
         (t/is (= "Seven" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= 2 (get-in @store [:persistence :remote-seq])))
         (t/is (= [:get-file-changes] (mapv first @requests))))))))

(t/deftest ^:async a-reconnect-reply-behind-websocket-does-not-certify-later-rows
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id  (uuid/next)
             page-id  (uuid/next)
             shape-id (uuid/next)
             row-6    (revision-row file-id 6 repair-session-id [(thp/rename page-id shape-id "Six")])
             row-7    (revision-row file-id 7 repair-session-id [(thp/rename page-id shape-id "Seven")])]
         (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Five"))
         (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
         (await (async/wait-for #(seq @requests) "catch-up starts" {:signal requests$}))
         (ptk/emit! store (dwn/handle-file-change (file-message file-id repair-session-id row-6))
                    (dwn/handle-file-change (file-message file-id repair-session-id row-7)))
         (await (async/wait-for-store store #(= 7 (get-in @store [:files file-id :revn])) "both rows apply"))
         (let [proof (get-in @store [:persistence :file-order file-id])
               reply {:vern 0 :head 6 :through 6 :rows [row-6]}]
           (t/is (= [] (order/get-catch-up-rows proof 5 nil reply)))
           (t/is (nil? (order/get-catch-up-rows proof 5 nil (assoc-in reply [:rows 0 :id] (uuid/next)))))
           (t/is (nil? (order/get-catch-up-rows proof 5 6 reply)))
           (rx/push! response reply))
         (await (async/settle))
         (t/is (= "Seven" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= 2 (get-in @store [:persistence :remote-seq])))
         (t/is (not (get-in @store [:persistence :file-order file-id :incremental-base])))
         (t/is (nil? (get-in @store [:persistence :catch-up])))
         (t/is (= [:get-file-changes] (mapv first @requests))))))))

(t/deftest ^:async a-cached-base-needs-a-full-read-and-a-replacement-invalidates-the-old-get
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id  (uuid/next)
             page-id  (uuid/next)
             shape-id (uuid/next)
             file     {:id file-id :vern 0 :revn 5 :data (thp/file-data page-id shape-id "A")}
             request  #(dps/request-catch-up file-id load-id {:reconnected true})]
         (await
          (mock/with-mocks*
            {cf/flags #{:file-catch-up}}
            (ptk/emit! store #(-> %
                                  (assoc :workspace-load-id load-id :current-page-id page-id)
                                  (assoc-in [:files file-id] file)
                                  (dps/file-base-loaded file))
                       (request))
            (await (async/wait-for #(seq @requests) "read B" {:signal requests$}))
            (t/is (= :get-file (ffirst @requests)))
            (t/is (= "no-store" (::rp/cache (meta (second (first @requests))))))
            (rx/push! response (assoc file :data (thp/file-data page-id shape-id "B")))
            (await (async/wait-for-store store #(= "B" (thp/shape-name store file-id page-id shape-id)) "B installs"))
            (ptk/emit! store (request))
            (await (async/wait-for #(= 2 (count @requests)) "read from B" {:signal requests$}))
            (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Replacement"))
            (rx/push! response {:vern 0 :head 6 :through 6
                                :rows [(revision-row file-id 6 repair-session-id
                                                     [(thp/rename page-id shape-id "Stale")])]})
            (await (async/settle))
            (t/is (= "Replacement" (thp/shape-name store file-id page-id shape-id)))
            (t/is (= [:get-file :get-file-changes] (mapv first @requests))))))))))

(defn- checked-rename
  [file-id page-id shape-id from to]
  (dch/commit {:file-id file-id :file-vern 0 :file-revn 5
               :redo-changes [(thp/rename page-id shape-id to)]
               :undo-changes [(update (thp/rename page-id shape-id from) :operations
                                      #(into [{:type :set-touched :touched nil}] %))]}))

(defn- system-row
  [page-id shape-id revn]
  {:origin :system :id (uuid/next) :revn revn
   :changes [{:type :patch-entry :page-id page-id :id shape-id :op :modify
              :tokens {:set {:stroke-color "Blue"}}}]})

(defn- system-message
  [file-id row]
  (-> row
      (dissoc :id)
      (assoc :type :file-change :file-id file-id :vern 0
             :catch-up-verified true :revision-ids [(:id row)])))

(t/deftest resolved-rows-require-consistent-identity-and-origin
  (let [row     (system-row (uuid/next) (uuid/next) 6)
        message (system-message (uuid/next) row)
        base    (order/loaded 0 5)
        next    (order/applied base message)
        check   #(order/decision base % false)
        rows    #(order/get-catch-up-rows next 6 nil {:head 7 :through 7 :vern 0 :rows [%]})]
    (t/is (= :apply (check message)))
    (t/is (= :ignore (order/decision next message false)))
    (t/is (= :reconcile (check (dissoc message :origin))))
    (t/is (= :reconcile (check (assoc message :session-id (uuid/next)))))
    (t/is (= :reconcile (check (assoc message :profile-id nil))))
    (t/is (= :reconcile (check (assoc message :revision-ids []))))
    (t/is (= :reconcile (order/decision next (assoc message :revn 7) false)))
    (t/is (= :reconcile (order/decision next (assoc message :revision-ids [(uuid/next)]) false)))
    (t/is (nil? (rows (assoc row :revn 7))))
    (t/is (some? (rows (assoc row :revn 7 :id (uuid/next)))))
    (t/is (nil? (rows (assoc row :revn 7 :id (uuid/next) :session-id (uuid/next)))))))

(t/deftest resolved-socket-row-without-replay-certificate-does-not-certify-catch-up
  (let [row     (system-row (uuid/next) (uuid/next) 6)
        message (dissoc (system-message (uuid/next) row) :catch-up-verified)
        base    (assoc (order/loaded 0 5) :incremental-base true)]
    (t/is (= :apply (order/decision base message false)))
    (let [applied (order/applied base message)]
      (t/is (order/proven-base? applied 6))
      (t/is (not (:incremental-base applied))))))

(t/deftest verified-redo-keeps-its-ordinary-envelope-without-becoming-a-resolved-effect
  (let [page    (uuid/next)
        shape   (uuid/next)
        file    (uuid/next)
        peer    (uuid/next)
        row     (revision-row file 6 peer [(thp/rename page shape "Peer")])
        message (assoc (file-message file peer row) :catch-up-verified true)
        base    (assoc (order/loaded 0 5) :incremental-base true)]
    (t/is (= :apply (order/decision base message false)))
    (t/is (:incremental-base (order/applied base message)))
    (t/is (= :reconcile (order/decision base (assoc message :origin :system) false)))))

(defn- open-versioned-file
  [store file-id load-id page-id shape-id]
  (let [file (with-meta {:id file-id :vern 0 :revn 5
                         :data (thp/file-data page-id shape-id "Original")}
               {::dps/fresh-file-read true})]
    (ptk/emit! store #(-> %
                          (assoc :workspace-load-id load-id :current-page-id page-id)
                          (assoc-in [:files file-id] file)
                          (dps/file-base-loaded file)))))

(defn- record-local-history
  "Install the undo consumer that normally belongs to initialize-workspace."
  [store]
  (rx/subs! #(ptk/emit! store %) (dwu/watch-commits (ptk/input-stream store))))

(defn- pending-action
  [file-id undo-group redo undo]
  (dch/commit {:file-id file-id :file-vern 0 :file-revn 5 :undo-group undo-group
               :redo-changes [redo] :undo-changes [undo]}))

(defn- ^:async check-page-undo
  [peer? earlier?]
  (await
   (with-persistence
     (^:async fn [{:keys [store file-id requests requests$ response]}]
       (let [[page shape new-page child] (repeatedly 4 uuid/next)
             subscription (record-local-history store)
             commits      (atom [])
             sub          (->> (ptk/input-stream store)
                               (rx/filter dch/commit?)
                               (rx/subs! #(swap! commits conj @%)))]
         (try
           (open-versioned-file store file-id (uuid/next) page shape)
           (when earlier?
             (ptk/emit! store (dch/commit-changes {:redo-changes [(thp/rename page shape "Mine")]
                                                   :undo-changes [(thp/rename page shape "Original")]})))
           (ptk/emit! store (dwp/create-page {:file-id file-id :page-id new-page}) ::dps/force-persist)
           (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests)
                                  "save the new page" {:signal requests$}))
           (rx/push! response (thp/save-response 5))
           (await (async/settle))
           (t/is (empty? (pcm/pending-commits (:persistence @store) file-id 0)))
           (t/is (= [{:type :del-page :id new-page}]
                    (:undo-changes (peek (get-in @store [:workspace-undo :items])))))
           (when peer?
             (let [obj (get-in (thp/file-data new-page child "Peer") [:pages-index new-page :objects child])]
               (ptk/emit! store (dps/apply-remote-message
                                 {:type :file-change :file-id file-id :vern 0 :revn 7
                                  :revision-ids [(uuid/next)] :session-id (uuid/next)
                                  :changes [{:type :add-obj :page-id new-page :id child
                                             :parent-id uuid/zero :frame-id uuid/zero :obj obj}]} nil))
               (await (async/settle))
               (t/is (= "Peer" (thp/shape-name store file-id new-page child)))))
           (reset! commits [])
           (ptk/emit! store dwu/undo ::dps/force-persist)
           (await (async/settle))
           (let [expected (cond
                            (not peer?) [{:type :del-page :id new-page}]
                            earlier? [(thp/rename page shape "Original")]
                            :else [])
                 saves    (filter #(= :update-file-v2 (first %)) @requests)]
             (t/is (= expected (mapcat :redo-changes @commits)))
             (t/is (= expected (mapcat :changes (get-in (second saves) [1 :commits]))))
             (t/is (= (if (seq expected) 2 1) (count saves)))
             (t/is (= "Original" (thp/shape-name store file-id page shape)))
             (if peer?
               (t/is (= "Peer" (thp/shape-name store file-id new-page child)))
               (t/is (nil? (get-in @store [:files file-id :data :pages-index new-page])))))
           (finally
             (rx/dispose! sub)
             (rx/dispose! subscription))))))))

(t/deftest ^:async a-saved-page-can-still-be-undone
  (await (check-page-undo false false)))

(t/deftest ^:async a-peer-shape-prevents-undoing-the-page-creation
  (await (check-page-undo true false)))

(t/deftest ^:async undo-skips-the-unsafe-page-and-reverts-the-previous-edit
  (await (check-page-undo true true)))

(defn- shape-edit
  [data page]
  (-> (pcb/empty-changes)
      (pcb/with-page (get-in data [:pages-index page]))
      (pcb/with-objects (get-in data [:pages-index page :objects]))))

(defn- ^:async check-container-undo
  [mode]
  (await
   (with-persistence
     (^:async fn [{:keys [store file-id requests requests$ response]}]
       (let [[page x parent container peer-shape peer] (repeatedly 6 uuid/next)
             sub       (record-local-history store)
             commits   (atom [])
             observed  (->> (ptk/input-stream store)
                            (rx/filter dch/commit?)
                            (rx/subs! #(swap! commits conj @%)))
             frame     (fn [id] (cts/setup-shape {:id id :name "Board" :type :frame
                                                  :parent-id uuid/zero :frame-id uuid/zero}))
             objects   #(get-in @store [:files file-id :data :pages-index page :objects])
             data      #(get-in @store [:files file-id :data])
             title     (fn [name] {:type :mod-page :id page :name name})
             rename    {:redo-changes [(title "Mine")] :undo-changes [(title "Page")]}
             earlier?  (#{:undo :jump} mode)
             n         (if earlier? 3 2)
             saves     #(filterv (comp #{:update-file-v2} first) @requests)]
         (try
           (open-versioned-file store file-id (uuid/next) page x)
           (ptk/emit! store
                      (fn [state]
                        (update-in state [:files file-id :data]
                                   (fn [data]
                                     (let [shape   (get-in data [:pages-index page :objects x])
                                           builder (-> (shape-edit data page)
                                                       (pcb/add-object (frame parent))
                                                       (pcb/change-parent parent [shape]))]
                                       (cpc/process-changes data (:redo-changes builder)))))))
           (when earlier? (ptk/emit! store (dch/commit-changes rename)))
           (ptk/emit! store (dch/commit-changes (pcb/add-object (shape-edit (data) page) (frame container))))
           (await (async/wait-for-store store #(some? (get (objects) container)) "create the container"))
           (ptk/emit! store (dch/commit-changes (pcb/change-parent (shape-edit (data) page) container [(get (objects) x)])))
           (when (= mode :jump)
             (ptk/emit! store (dch/commit-changes {:redo-changes [(thp/rename page x "Later")]
                                                   :undo-changes [(thp/rename page x "Original")]})))
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for #(= 1 (count (saves))) "save the two actions" {:signal requests$}))
           (rx/push! response (thp/save-response 5))
           (await (async/settle))
           (let [items (get-in @store [:workspace-undo :items])]
             (t/is (= (cond-> n (= mode :jump) inc) (count items)))
             (t/is (= (count items) (count (set (map :undo-group items)))))
             (t/is (= :del-obj (:type (first (:undo-changes (items (- n 2)))))))
             (t/is (= parent (:parent-id (first (:undo-changes (items (dec n))))))))
           (t/is (= container (:parent-id (get (objects) x))))
           (t/is (empty? (pcm/pending-commits (:persistence @store) file-id 0)))
           (when-not (= mode :control)
             (let [peer-obj (cts/setup-shape {:id peer-shape :type :rect :name "Peer"
                                              :parent-id parent :frame-id parent})
                   change   {:type :add-obj :page-id page :id peer-shape :parent-id parent :frame-id parent :obj peer-obj}
                   row      (revision-row file-id 7 peer [change])]
               (ptk/emit! store (dwn/handle-file-change (file-message file-id peer row)))
               (await (async/wait-for-store store #(some? (get (objects) peer-shape)) "install the peer shape"))
               (t/is (= [peer-shape] (:shapes (get (objects) parent))))
               (t/is (empty? (pcm/pending-commits (:persistence @store) file-id 0)))))
           (reset! commits [])
           (ptk/emit! store (if (= mode :jump) (dwu/undo-to-index -1) dwu/undo))
           (await (async/settle))
           (when (= mode :control)
             (t/is (= parent (:parent-id (get (objects) x))))
             (ptk/emit! store dwu/undo)
             (await (async/settle)))
           (ptk/emit! store ::dps/force-persist)
           (await (async/settle))
           (if (= mode :control)
             (do
               (t/is (nil? (get (objects) container)))
               (t/is (= parent (:parent-id (get (objects) x)))))
             (do
               (t/is (= container (:parent-id (get (objects) x))))
               (t/is (some? (get (objects) container)))
               (t/is (some? (get (objects) peer-shape)))
               (t/is (not-any? #(= :del-obj (:type %)) (mapcat :redo-changes @commits)))
               (t/is (not-any? #(= :del-obj (:type %)) (mapcat :changes (get-in (second (saves)) [1 :commits]))))
               (t/is (= (if earlier? 2 1) (count (saves))))
               (when earlier?
                 (t/is (= "Page" (get-in (data) [:pages-index page :name])))
                 (t/is (= "Original" (:name (get (objects) x)))))))
           (finally
             (rx/dispose! observed)
             (rx/dispose! sub))))))))

(t/deftest ^:async a-discarded-move-cannot-make-container-undo-delete-a-preexisting-shape
  (await (check-container-undo :undo)))

(t/deftest ^:async jumping-past-a-discarded-move-protects-the-shape
  (await (check-container-undo :jump)))

(t/deftest ^:async a-discarded-move-without-independent-history-sends-no-undo
  (await (check-container-undo :alone)))

(t/deftest ^:async undo-can-remove-the-container-after-returning-its-shape
  (await (check-container-undo :control)))

(defn- replacement-answer
  [page id revn]
  (let [answer (thp/save-response revn)
        edit   (peek (:written answer))]
    (assoc answer :repair {:id (:id edit) :revn (:revn edit) :position :replace-edit
                           :changes [{:type :patch-entry :op :modify :page-id page :id id
                                      :set {:name "Final"}}]})))

(defn- token-set-edit
  [data id token-set]
  (-> (pcb/empty-changes)
      (pcb/with-library-data data)
      (pcb/set-token-set id token-set)))

(defn- token-theme-edit
  [data theme]
  (-> (pcb/empty-changes)
      (pcb/with-library-data data)
      (pcb/set-token-theme (:id theme) theme)))

(defn- ^:async check-peer-theme-reference
  [read? existing? member?]
  (await
   (mock/with-mocks*
     {cf/flags (if read? #{} #{:file-catch-up})}
     (do
       (await
        (with-persistence
          (^:async fn [{:keys [store file-id requests requests$ response]}]
            (let [[page shape id theme-id load-id peer] (repeatedly 6 uuid/next)
                  sub    (record-local-history store)
                  brand  (tokens/make-token-set :id id :name "Brand")
                  theme  (tokens/make-token-theme :id theme-id :name "Theme")
                  data   #(get-in @store [:files file-id :data])
                  saves  #(filterv (comp #{:update-file-v2} first) @requests)
                  title  (fn [name] {:type :mod-page :id page :name name})]
              (try
                (open-versioned-file store file-id load-id page shape)
                (ptk/emit! store #(assoc-in % [:files file-id :data :tokens-lib]
                                            (cond-> (tokens/make-tokens-lib) existing? (tokens/add-theme theme)))
                           (dch/commit-changes {:redo-changes [(title "Mine")] :undo-changes [(title "Page")]}))
                (ptk/emit! store (dch/commit-changes (token-set-edit (data) id brand)) ::dps/force-persist)
                (await (async/wait-for #(= 1 (count (saves))) "save the set" {:signal requests$}))
                (rx/push! response (thp/save-response 5))
                (await (async/settle))
                (t/is (empty? (pcm/pending-commits (:persistence @store) file-id 0)))
                (t/is (= [{:type :set-token-set :id id :attrs nil}]
                         (:undo-changes (peek (get-in @store [:workspace-undo :items])))))
                (let [base  (get-in @store [:files file-id])
                      theme (cond-> (assoc theme :description "Peer") member? (tokens/enable-set "Brand"))
                      after (cpc/process-changes (:data base) (:redo-changes (token-theme-edit (:data base) theme)))
                      row   (assoc (revision-row file-id 7 peer (replay/derive-resolved base (assoc base :data after)))
                                   :catch-up-verified true)]
                  (if read?
                    (do
                      (ptk/emit! store (dps/reconcile-invalidated-file {:file-id file-id :vern 0 :revn 7} load-id))
                      (await (async/wait-for #(some (comp #{:get-file} first) @requests)
                                             "read the peer theme" {:signal requests$}))
                      (rx/push! response (assoc base :revn 7 :data after)))
                    (ptk/emit! store (dwn/handle-file-change (file-message file-id peer row))))
                  (await (async/wait-for-store store #(= 7 (get-in @store [:files file-id :revn]))
                                               "install the peer theme")))
                (t/is (= "Peer" (:description (tokens/get-theme (:tokens-lib (data)) theme-id))))
                (ptk/emit! store dwu/undo ::dps/force-persist)
                (await (async/wait-for #(= 2 (count (saves))) "save the undo" {:signal requests$}))
                (let [changes (mapcat :changes (get-in (second (saves)) [1 :commits]))]
                  (if member?
                    (do
                      (t/is (= [(title "Page")] changes))
                      (t/is (some? (tokens/get-set (:tokens-lib (data)) id)))
                      (t/is (= #{"Brand"} (:sets (tokens/get-theme (:tokens-lib (data)) theme-id)))))
                    (do
                      (t/is (= [{:type :set-token-set :id id :attrs nil}] changes))
                      (t/is (nil? (tokens/get-set (:tokens-lib (data)) id))))))
                (t/is (= "Peer" (:description (tokens/get-theme (:tokens-lib (data)) theme-id))))
                (finally (rx/dispose! sub)))))))))))

(t/deftest ^:async undo-cannot-delete-a-set-added-to-an-existing-peer-theme
  (await (check-peer-theme-reference false true true)))

(t/deftest ^:async a-full-read-protects-a-set-referenced-by-a-new-peer-theme
  (await (check-peer-theme-reference true false true)))

(t/deftest ^:async an-unrelated-theme-edit-does-not-prevent-undoing-a-set-creation
  (await (check-peer-theme-reference false true false)))

(defn- import-token-library
  [data lib]
  (-> (pcb/empty-changes)
      (pcb/with-library-data data)
      (pcb/set-tokens-lib lib)
      (pcb/set-tokens-status (cfo/make-tokens-status-from-lib lib))))

(defn- editor-saves
  [requests]
  (into [] (keep (fn [[cmd params]] (when (= :update-file-v2 cmd) params))) @requests))

(defn- ^:async save-history-step
  [{:keys [store file-id requests requests$ response answers]} event]
  (let [n (count (editor-saves requests))]
    (ptk/emit! store event ::dps/force-persist)
    (await (async/wait-for #(< n (count (editor-saves requests))) "send the history step" {:signal requests$}))
    (let [{:keys [revn vern] :as saved} (nth (editor-saves requests) n)
          ack   (thp/save-response revn vern)]
      (await (thp/answer! response answers ack))
      (await (async/wait-for-store store
                                   #(and (= (order/get-saved-revn ack) (get-in @store [:files file-id :revn]))
                                         (empty? (pcm/pending-commits (:persistence @store) file-id vern)))
                                   "confirm the history step"))
      (into [] (mapcat :changes) (:commits saved)))))

(defn- ^:async install-peer-token-edit
  [{:keys [store file-id requests requests$ response]} load-id other read?]
  (let [base    (get-in @store [:files file-id])
        revn    (inc (:revn base))
        vern    (:vern base)
        other'  (tokens/set-description other "Peer")
        changes (token-set-edit (:data base) (tokens/get-id other) other')
        after   (cpc/process-file-changes base (:redo-changes changes))]
    (if read?
      (do
        (ptk/emit! store (dps/reconcile-invalidated-file {:file-id file-id :vern vern :revn revn} load-id))
        (await (async/wait-for #(some (comp #{:get-file} first) @requests) "read the peer library"
                               {:signal requests$}))
        (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
        (rx/push! response (assoc after :revn revn)))
      (let [peer (uuid/next)
            row  (assoc (revision-row file-id revn peer (replay/derive-resolved base after))
                        :catch-up-verified true)]
        (t/is (= [:patch-data] (mapv :type (:changes row))))
        (ptk/emit! store (dwn/handle-file-change (file-message file-id peer row)))))
    (await (async/wait-for-store store #(= revn (get-in @store [:files file-id :revn]))
                                 "install the peer library"))
    (t/is (= (if read? [:get-file] []) (into [] (remove #{:update-file-v2}) (map first @requests))))))

(defn- ^:async check-import-theme-history
  [mode]
  (await
   (mock/with-mocks*
     {cf/flags (if (#{:jump :missing} mode) #{} #{:file-catch-up})}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id requests] :as fixture}]
          (let [[page shape theme-id load-id] (repeatedly 4 uuid/next)
                brand     (tokens/make-token-set :name "Color/Brand")
                imported  (tokens/make-token-set :name "Color/Brand")
                stable    (tokens/make-token-set :name "Stable")
                other     (tokens/make-token-set :name "Other")
                name      (if (= mode :safe) "Stable" "Color/Brand")
                theme     (tokens/make-token-theme :id theme-id :name "Dark" :sets #{name}
                                                   :modified-at (ct/inst 12000) :external-id "dark")
                base      (cond-> (-> (tokens/make-tokens-lib) (tokens/add-set stable) (tokens/add-set other))
                            (not= mode :missing) (tokens/add-set brand)
                            (= mode :undo) (tokens/add-theme theme))
                library   (-> (tokens/make-tokens-lib)
                              (tokens/add-set imported) (tokens/add-set stable) (tokens/add-set other))
                items     #(get-in @store [:workspace-undo :items])
                index     #(get-in @store [:workspace-undo :index])
                data      #(get-in @store [:files file-id :data])
                lib       #(:tokens-lib (data))
                bind      #(tokens/get-id (tokens/get-set-by-name (lib) %))
                got       #(tokens/get-theme (lib) theme-id)
                step      (partial save-history-step fixture)
                sub       (record-local-history store)
                commits   (atom [])
                observed  (->> (ptk/input-stream store) (rx/filter dch/commit?) (rx/subs! #(swap! commits conj @%)))
                title     {:type :mod-page :id page :name "Local page"}
                edit      (thp/rename page shape "Local shape")
                earlier   (cond-> []
                            (#{:websocket :jump :undo} mode) (conj title)
                            (= mode :jump) (conj edit))]
            (try
              (open-versioned-file store file-id load-id page shape)
              (ptk/emit! store #(assoc-in % [:files file-id :data :tokens-lib] base))
              (when (some #{title} earlier)
                (await (step (dch/commit-changes {:redo-changes [title]
                                                  :undo-changes [(assoc title :name "Page")]}))))
              (when (some #{edit} earlier)
                (await (step (dch/commit-changes {:redo-changes [edit]
                                                  :undo-changes [(thp/rename page shape "Original")]}))))
              (when (= mode :undo)
                (await (step (dch/commit-changes (-> (pcb/empty-changes)
                                                     (pcb/with-library-data (data))
                                                     (pcb/set-token-theme theme-id nil))))))
              (await (step (dch/commit-changes (import-token-library (data) library))))
              (when-not (= mode :undo)
                (await (step (dch/commit-changes (token-theme-edit (data) theme))))
                (dotimes [_ (+ 2 (count earlier))]
                  (await (step dwu/undo))))
              (t/is (nil? (got)))
              (t/is (= (+ 2 (count earlier)) (count (items))))
              (t/is (= (if (= mode :undo) (dec (count (items))) -1) (index)))
              (t/is (= (cond
                         (= mode :missing) nil
                         (= mode :undo) (tokens/get-id imported)
                         :else (tokens/get-id brand))
                       (bind "Color/Brand")))
              (if (= mode :clean)
                (do
                  (await (step dwu/redo))
                  (await (step dwu/redo))
                  (t/is (= #{"Color/Brand"} (:sets (got))))
                  (t/is (= (tokens/get-id imported) (bind "Color/Brand"))))
                (do
                  (await (install-peer-token-edit fixture load-id other (#{:jump :missing} mode)))
                  (reset! commits [])
                  (cond
                    (= mode :missing)
                    (let [n (count (editor-saves requests))]
                      (ptk/emit! store dwu/redo ::dps/force-persist)
                      (await (async/settle))
                      (t/is (= n (count (editor-saves requests))))
                      (t/is (empty? @commits)))

                    (= mode :safe)
                    (let [sent (await (step dwu/redo))]
                      (t/is (= [:set-token-theme] (mapv :type sent)))
                      (t/is (= #{"Stable"} (:sets (got))))
                      (t/is (= (tokens/get-id stable) (bind "Stable"))))

                    :else
                    (let [event    (case mode
                                     :jump (dwu/undo-to-index (dec (count (items))))
                                     :undo dwu/undo
                                     dwu/redo)
                          expected (if (= mode :undo) [(assoc title :name "Page")] earlier)
                          sent     (await (step event))]
                      (t/is (= expected (into [] (mapcat :redo-changes) @commits) sent))))
                  (when-not (= mode :safe) (t/is (nil? (got))))
                  (t/is (= "Peer" (tokens/get-description (tokens/get-set (lib) (tokens/get-id other)))))))
              (finally
                (rx/dispose! observed)
                (rx/dispose! sub))))))))))

(t/deftest ^:async a-peer-edit-prevents-redoing-the-theme-with-the-wrong-set
  (await (check-import-theme-history :websocket)))

(t/deftest ^:async a-full-read-keeps-both-safe-actions-in-a-redo-jump
  (await (check-import-theme-history :jump)))

(t/deftest ^:async a-discarded-import-with-no-safe-redo-sends-no-save
  (await (check-import-theme-history :missing)))

(t/deftest ^:async a-theme-can-redo-with-the-same-set-after-discarding-the-import
  (await (check-import-theme-history :safe)))

(t/deftest ^:async without-a-peer-edit-redo-restores-the-imported-set-and-theme
  (await (check-import-theme-history :clean)))

(t/deftest ^:async undo-skips-a-theme-that-needs-the-library-it-cannot-restore
  (await (check-import-theme-history :undo)))

(defn- token-route-builder
  [data]
  (-> (pcb/empty-changes)
      (pcb/with-library-data data)))

(defn- rename-history-page
  [data page]
  (pcb/mod-page (pcb/empty-changes) (get-in data [:pages-index page]) {:name "Local page"}))

(defn- get-token-set-id
  [data name]
  (tokens/get-id (tokens/get-set-by-name (:tokens-lib data) name)))

(defn- get-token-set-description
  [data token-set]
  (tokens/get-description (tokens/get-set (:tokens-lib data) (tokens/get-id token-set))))

(defn- ^:async with-token-route-history
  [read? library f]
  (await
   (mock/with-mocks*
     {cf/flags (if read? #{} #{:file-catch-up})}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id] :as fixture}]
          (let [[page shape load-id] (repeatedly 3 uuid/next)
                commits  (atom [])
                history  (record-local-history store)
                observed (->> (ptk/input-stream store)
                              (rx/filter dch/commit?)
                              (rx/map deref)
                              (rx/filter #(= :local (:source %)))
                              (rx/subs! #(swap! commits conj %)))]
            (try
              (open-versioned-file store file-id load-id page shape)
              (ptk/emit! store #(assoc-in % [:files file-id :data :tokens-lib] library))
              (await (f (assoc fixture
                               :page page :load-id load-id :commits commits :read? read?
                               :data #(get-in @store [:files file-id :data])
                               :items #(get-in @store [:workspace-undo :items])
                               :index #(get-in @store [:workspace-undo :index])
                               :step (partial save-history-step fixture))))
              (finally
                (rx/dispose! observed)
                (rx/dispose! history))))))))))

(defn- ^:async reconcile-token-route-history
  [{:keys [store file-id data load-id read?] :as fixture} other]
  (t/is (empty? (pcm/pending-commits (:persistence @store) file-id))
        "No pending commits for the file in either the queue or the buffer")
  (await (install-peer-token-edit fixture load-id other read?))
  (t/is (= "Peer" (get-token-set-description (data) other))))

(defn- ^:async check-token-route-replay
  [{:keys [commits requests step]} event expected]
  (let [before   (count (editor-saves requests))
        expected [(vec expected)]]
    (reset! commits [])
    (await (step event))
    (let [saves (editor-saves requests)]
      (t/is (= (inc before) (count saves)))
      (t/is (= expected (mapv :redo-changes @commits)))
      (t/is (= expected (mapv :changes (:commits (peek saves))))))))

(t/deftest ^:async websocket-reconciliation-skips-redo-that-would-rename-the-wrong-token-set
  (let [brand    (tokens/make-token-set :name "Color/Brand")
        imported (tokens/make-token-set :name "Color/Brand")
        other    (tokens/make-token-set :name "Other")
        theme    (tokens/make-token-theme :name "Dark" :sets #{"Palette/Brand"})
        base     (-> (tokens/make-tokens-lib) (tokens/add-set brand) (tokens/add-set other))
        library  (-> (tokens/make-tokens-lib) (tokens/add-set imported) (tokens/add-set other))]
    (await
     (with-token-route-history
       false base
       (^:async fn [{:keys [page data items index step] :as fixture}]
         (await (step (dch/commit-changes (import-token-library (data) library))))
         (await (step (dch/commit-changes
                       (pcb/rename-token-set-group (token-route-builder (data)) ["Color"] "Palette"))))
         (await (step (dch/commit-changes (token-theme-edit (data) theme))))
         ;; Leave the independent action after the unsafe actions in redo order.
         (let [page-edit (rename-history-page (data) page)]
           (await (step (dch/commit-changes page-edit)))
           (t/is (= (tokens/get-id imported) (get-token-set-id (data) "Palette/Brand")))
           (dotimes [_ 4]
             (await (step dwu/undo)))
           (t/is (= 4 (count (items))))
           (t/is (= -1 (index)))
           (t/is (= (tokens/get-id brand) (get-token-set-id (data) "Color/Brand")))
           (t/is (nil? (get-token-set-id (data) "Palette/Brand")))
           (let [independent (peek (items))]
             (await (reconcile-token-route-history fixture other))
             (t/is (= [independent] (items)))
             (t/is (= -1 (index))))
           (await (check-token-route-replay fixture dwu/redo (:redo-changes page-edit)))
           (t/is (= 0 (index)))
           (t/is (= "Local page" (get-in (data) [:pages-index page :name])))
           (t/is (= (tokens/get-id brand) (get-token-set-id (data) "Color/Brand")))
           (t/is (nil? (get-token-set-id (data) "Palette/Brand")))
           (t/is (nil? (tokens/get-theme (:tokens-lib (data)) (tokens/get-id theme))))
           (t/is (= "Peer" (get-token-set-description (data) other)))))))))

(t/deftest ^:async websocket-reconciliation-skips-undo-that-would-rename-the-wrong-token-set
  (let [brand    (tokens/make-token-set :name "Color/Brand")
        imported (tokens/make-token-set :name "Palette/Brand")
        other    (tokens/make-token-set :name "Other")
        theme    (tokens/make-token-theme :name "Dark" :sets #{"Color/Brand"})
        base     (-> (tokens/make-tokens-lib)
                     (tokens/add-set brand)
                     (tokens/add-set other)
                     (tokens/add-theme theme))
        library  (-> (tokens/make-tokens-lib) (tokens/add-set imported) (tokens/add-set other))]
    (await
     (with-token-route-history
       false base
       (^:async fn [{:keys [page data items index step] :as fixture}]
         (let [page-edit (rename-history-page (data) page)]
           (await (step (dch/commit-changes page-edit)))
           (await (step (dch/commit-changes
                         (pcb/set-token-theme (token-route-builder (data)) (tokens/get-id theme) nil))))
           (await (step (dch/commit-changes
                         (pcb/rename-token-set-group (token-route-builder (data)) ["Color"] "Palette"))))
           (await (step (dch/commit-changes (import-token-library (data) library))))
           (t/is (= 4 (count (items))))
           (t/is (= 3 (index)))
           (t/is (= (tokens/get-id imported) (get-token-set-id (data) "Palette/Brand")))
           (t/is (nil? (get-token-set-id (data) "Color/Brand")))
           (let [independent (first (items))]
             (await (reconcile-token-route-history fixture other))
             (t/is (= [independent] (items)))
             (t/is (= 0 (index))))
           (await (check-token-route-replay fixture dwu/undo (:undo-changes page-edit)))
           (t/is (= -1 (index)))
           (t/is (= "Page" (get-in (data) [:pages-index page :name])))
           (t/is (= (tokens/get-id imported) (get-token-set-id (data) "Palette/Brand")))
           (t/is (nil? (get-token-set-id (data) "Color/Brand")))
           (t/is (nil? (tokens/get-theme (:tokens-lib (data)) (tokens/get-id theme))))
           (t/is (= "Peer" (get-token-set-description (data) other)))))))))

(t/deftest ^:async full-read-reconciliation-keeps-a-token-set-rename-and-its-theme-in-a-redo-jump
  (let [brand    (tokens/make-token-set :name "Color/Old")
        edited   (tokens/make-token-set :name "Imported")
        other    (tokens/make-token-set :name "Other")
        theme    (tokens/make-token-theme :name "Dark" :sets #{"Color/Brand"})
        base     (-> (tokens/make-tokens-lib)
                     (tokens/add-set brand)
                     (tokens/add-set edited)
                     (tokens/add-set other))]
    (await
     (with-token-route-history
       true base
       (^:async fn [{:keys [data items index step] :as fixture}]
         (let [import-lib (fn [description]
                            (tokens/update-set (:tokens-lib (data)) (tokens/get-id edited)
                                               #(tokens/set-description % description)))]
           (await (step (dch/commit-changes (import-token-library (data) (import-lib "First import")))))
           (let [rename-set (pcb/rename-token-set (token-route-builder (data)) (tokens/get-id brand) "Color/Brand")]
             (await (step (dch/commit-changes rename-set)))
             (await (step (dch/commit-changes (import-token-library (data) (import-lib "Second import")))))
             (let [add-theme (token-theme-edit (data) theme)]
               (await (step (dch/commit-changes add-theme)))
               (t/is (= (tokens/get-id brand) (get-token-set-id (data) "Color/Brand")))
               (dotimes [_ 4]
                 (await (step dwu/undo)))
               (t/is (= 4 (count (items))))
               (t/is (= -1 (index)))
               (t/is (= (tokens/get-id brand) (get-token-set-id (data) "Color/Old")))
               (t/is (nil? (get-token-set-id (data) "Color/Brand")))
               (let [[_ renamed _ themed] (items)]
                 (await (reconcile-token-route-history fixture other))
                 (t/is (= [renamed themed] (items)))
                 (t/is (= -1 (index))))
               (let [jump     (dwu/undo-to-index (dec (count (items))))
                     expected (into (:redo-changes rename-set) (:redo-changes add-theme))]
                 (await (check-token-route-replay fixture jump expected)))
               (t/is (= 1 (index)))
               (t/is (= (tokens/get-id brand) (get-token-set-id (data) "Color/Brand")))
               (t/is (nil? (get-token-set-id (data) "Color/Old")))
               (t/is (= #{"Color/Brand"} (:sets (tokens/get-theme (:tokens-lib (data)) (tokens/get-id theme)))))
               (t/is (= "Peer" (get-token-set-description (data) other)))))))))))

(defn- wait-for-token-history-saves
  [store]
  (async/wait-for-store store
                        #(let [{:keys [queue buffer]} (:persistence @store)]
                           (and (empty? queue) (empty? buffer)))
                        "drain the save queue and buffer before the peer edit"))

(t/deftest ^:async websocket-reconciliation-skips-a-group-rename-with-an-unsafe-inverse
  (let [brand   (tokens/make-token-set :name "Color/Brand")
        extra   (tokens/make-token-set :name "Palette/Extra")
        other   (tokens/make-token-set :name "Other")
        theme   (tokens/make-token-theme :name "Dark" :sets #{"Palette/Extra"})
        library (-> (tokens/make-tokens-lib) (tokens/add-set brand) (tokens/add-set other))
        base    (-> library (tokens/add-set extra) (tokens/add-theme theme))]
    (await
     (with-token-route-history
       false base
       (^:async fn [{:keys [store page data items index step] :as fixture}]
         (let [set-id     #(get-token-set-id (data) %)
               theme-sets #(:sets (tokens/get-theme (:tokens-lib (data)) (:id theme)))]
           (await (step (dch/commit-changes (import-token-library (data) library))))
           (await (step (dch/commit-changes
                         (pcb/rename-token-set-group (token-route-builder (data)) ["Color"] "Palette"))))
           (t/is (= (tokens/get-id brand) (set-id "Palette/Brand")))
           (t/is (nil? (set-id "Palette/Extra")))
           (let [page-edit (rename-history-page (data) page)]
             (await (step (dch/commit-changes page-edit)))
             (dotimes [_ 3]
               (await (step dwu/undo)))
             (t/is (= 3 (count (items))))
             (t/is (= -1 (index)))
             (let [independent (peek (items))]
               (await (wait-for-token-history-saves store))
               (await (reconcile-token-route-history fixture other))
               (t/is (= [independent] (items)))
               (t/is (= -1 (index))))
             (await (check-token-route-replay fixture dwu/redo (:redo-changes page-edit)))
             (t/is (= 0 (index)))
             (t/is (= "Local page" (get-in (data) [:pages-index page :name])))
             (t/is (= (tokens/get-id extra) (set-id "Palette/Extra")))
             (t/is (= #{"Palette/Extra"} (theme-sets)))
             (await (check-token-route-replay fixture dwu/undo (:undo-changes page-edit)))
             (t/is (= -1 (index)))
             (t/is (= "Page" (get-in (data) [:pages-index page :name])))
             (t/is (= (tokens/get-id brand) (set-id "Color/Brand")))
             (t/is (= (tokens/get-id extra) (set-id "Palette/Extra")))
             (t/is (nil? (set-id "Color/Extra")))
             (t/is (= #{"Palette/Extra"} (theme-sets)))
             (t/is (= "Peer" (get-token-set-description (data) other))))))))))

(t/deftest ^:async full-read-reconciliation-skips-an-edit-of-a-discarded-imported-token
  (let [original (tokens/make-token :name "spacing" :type :spacing :value "8px")
        imported (tokens/make-token :name "spacing" :type :spacing :value "16px")
        brand    (tokens/add-token- (tokens/make-token-set :name "Color/Old") original)
        brand-id (tokens/get-id brand)
        other    (tokens/make-token-set :name "Other")
        base     (-> (tokens/make-tokens-lib) (tokens/add-set brand) (tokens/add-set other))
        library  (tokens/add-token base brand-id imported)]
    (await
     (with-token-route-history
       true base
       (^:async fn [{:keys [store page data items index step] :as fixture}]
         (await (step (dch/commit-changes (import-token-library (data) library))))
         (await (step (dch/commit-changes
                       (pcb/rename-token-set (token-route-builder (data)) brand-id "Color/Brand"))))
         (let [token (tokens/get-token (:tokens-lib (data)) brand-id (:id imported))
               edit  (pcb/set-token (token-route-builder (data)) brand-id (:id token)
                                    (assoc token :description "Local description"))]
           (await (step (dch/commit-changes edit))))
         (let [page-edit (rename-history-page (data) page)]
           (await (step (dch/commit-changes page-edit)))
           (t/is (= brand-id (get-token-set-id (data) "Color/Brand")))
           (t/is (= [(:id imported) "16px" "Local description"]
                    ((juxt :id :value :description)
                     (tokens/get-token-by-name (:tokens-lib (data)) "Color/Brand" "spacing"))))
           (dotimes [_ 4]
             (await (step dwu/undo)))
           (t/is (= 4 (count (items))))
           (t/is (= -1 (index)))
           (let [independent (peek (items))]
             (await (wait-for-token-history-saves store))
             (await (reconcile-token-route-history fixture other))
             (t/is (= [independent] (items)))
             (t/is (= -1 (index))))
           (await (check-token-route-replay fixture (dwu/undo-to-index (dec (count (items))))
                                            (:redo-changes page-edit)))
           (t/is (= 0 (index)))
           (t/is (= "Local page" (get-in (data) [:pages-index page :name])))
           (t/is (= brand-id (get-token-set-id (data) "Color/Old")))
           (t/is (nil? (get-token-set-id (data) "Color/Brand")))
           (t/is (= [(:id original) "8px" ""]
                    ((juxt :id :value :description)
                     (tokens/get-token-by-name (:tokens-lib (data)) "Color/Old" "spacing"))))
           (t/is (nil? (tokens/get-token (:tokens-lib (data)) brand-id (:id imported))))
           (t/is (= "Peer" (get-token-set-description (data) other)))))))))

(t/deftest ^:async full-read-reconciliation-redoes-a-theme-with-the-original-token-set
  (let [spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        brand    (tokens/add-token- (tokens/make-token-set :name "Color/Old") spacing)
        brand-id (tokens/get-id brand)
        other    (tokens/make-token-set :name "Other")
        theme    (tokens/make-token-theme :name "Dark" :sets #{"Color/Old"})
        base     (-> (tokens/make-tokens-lib) (tokens/add-set brand) (tokens/add-set other))
        library  (tokens/add-token base brand-id (assoc spacing :value "16px"))]
    (await
     (with-token-route-history
       true base
       (^:async fn [{:keys [store page data items index step] :as fixture}]
         (await (step (dch/commit-changes (import-token-library (data) library))))
         (await (step (dch/commit-changes
                       (pcb/rename-token-set (token-route-builder (data)) brand-id "Color/Brand"))))
         (let [second-import (tokens/update-set (:tokens-lib (data)) brand-id #(tokens/rename % "Color/Old"))]
           (await (step (dch/commit-changes (import-token-library (data) second-import)))))
         (let [add-theme (token-theme-edit (data) theme)]
           (await (step (dch/commit-changes add-theme)))
           ;; Keep another redo available so a missing theme fails on the saved payload.
           (await (step (dch/commit-changes (rename-history-page (data) page))))
           (t/is (= "16px" (:value (tokens/get-token-by-name (:tokens-lib (data)) "Color/Old" "spacing"))))
           (dotimes [_ 5]
             (await (step dwu/undo)))
           (t/is (= 5 (count (items))))
           (t/is (= -1 (index)))
           (let [[_ _ _ themed independent] (items)]
             (await (wait-for-token-history-saves store))
             (await (reconcile-token-route-history fixture other))
             (t/is (= [themed independent] (items)))
             (t/is (= -1 (index))))
           (await (check-token-route-replay fixture dwu/redo (:redo-changes add-theme)))
           (t/is (= 0 (index)))
           (t/is (= "Page" (get-in (data) [:pages-index page :name])))
           (t/is (= brand-id (get-token-set-id (data) "Color/Old")))
           (t/is (nil? (get-token-set-id (data) "Color/Brand")))
           (t/is (= "8px" (:value (tokens/get-token-by-name (:tokens-lib (data)) "Color/Old" "spacing"))))
           (t/is (= #{"Color/Old"} (:sets (tokens/get-theme (:tokens-lib (data)) (:id theme)))))
           (t/is (= "Peer" (get-token-set-description (data) other)))))))))

(t/deftest ^:async full-read-redo-jump-keeps-the-token-value-edit-without-the-discarded-description
  (let [spacing  (tokens/make-token :name "spacing" :type :spacing :value "16px")
        brand    (tokens/add-token- (tokens/make-token-set :name "Color/Old") spacing)
        brand-id (tokens/get-id brand)
        token-id (:id spacing)
        other    (tokens/make-token-set :name "Other")
        base     (-> (tokens/make-tokens-lib) (tokens/add-set brand) (tokens/add-set other))]
    (await
     (with-token-route-history
       true base
       (^:async fn [{:keys [store data items index step] :as fixture}]
         (let [get-spacing #(tokens/get-token-by-name (:tokens-lib (data)) "Color/Old" "spacing")
               edit-token  #(pcb/set-token (token-route-builder (data)) brand-id token-id %)
               token-state #(select-keys (get-spacing) [:id :value :description])
               value-edit  (edit-token (assoc (get-spacing) :value "8px"))]
           (await (step (dch/commit-changes value-edit)))
           ;; Import the original value without changing the set, name or token ID.
           (await (step (dch/commit-changes (import-token-library (data) base))))
           (await (step (dch/commit-changes (edit-token (assoc (get-spacing) :description "Local description")))))
           (t/is (= {:id token-id :value "16px" :description "Local description"} (token-state)))
           (dotimes [_ 3]
             (await (step dwu/undo)))
           (t/is (= 3 (count (items))))
           (t/is (= -1 (index)))
           (t/is (= {:id token-id :value "16px" :description ""} (token-state)))
           (let [value-entry (first (items))]
             (await (wait-for-token-history-saves store))
             (await (reconcile-token-route-history fixture other))
             (t/is (= [value-entry] (items)))
             (t/is (= -1 (index))))
           (await (check-token-route-replay fixture (dwu/undo-to-index (dec (count (items))))
                                            (:redo-changes value-edit)))
           (t/is (= 0 (index)))
           (t/is (= brand-id (get-token-set-id (data) "Color/Old")))
           (t/is (= {:id token-id :value "8px" :description ""} (token-state)))
           (t/is (= "Peer" (get-token-set-description (data) other)))))))))

(t/deftest ^:async websocket-reconciliation-skips-a-theme-edit-with-an-unsafe-inverse
  (let [spacing  (tokens/make-token :name "spacing" :type :spacing :value "8px")
        brand    (tokens/add-token- (tokens/make-token-set :name "Color/Old") spacing)
        brand-id (tokens/get-id brand)
        stable   (tokens/make-token-set :name "Stable")
        other    (tokens/make-token-set :name "Other")
        theme    (tokens/make-token-theme :name "Dark" :sets #{"Color/Old"})
        base     (-> (tokens/make-tokens-lib)
                     (tokens/add-set brand)
                     (tokens/add-set stable)
                     (tokens/add-set other)
                     (tokens/add-theme theme))
        library  (tokens/add-token base brand-id (assoc spacing :value "16px"))]
    (await
     (with-token-route-history
       false base
       (^:async fn [{:keys [store page data items index step] :as fixture}]
         (let [get-theme #(tokens/get-theme (:tokens-lib (data)) (:id theme))]
           (await (step (dch/commit-changes (import-token-library (data) library))))
           (await (step (dch/commit-changes
                         (pcb/rename-token-set (token-route-builder (data)) brand-id "Color/Brand"))))
           (t/is (= brand-id (get-token-set-id (data) "Color/Brand")))
           (t/is (= #{"Color/Brand"} (:sets (get-theme))))
           (let [theme-edit (clo/generate-update-token-theme (token-route-builder (data))
                                                             (assoc (get-theme) :sets #{"Stable"}))
                 summarize  (fn [changes] (mapv (juxt :type #(get-in % [:attrs :sets])) changes))]
             (t/is (= [[:set-token-theme #{"Stable"}]] (summarize (:redo-changes theme-edit))))
             (t/is (= [[:set-token-theme #{"Color/Brand"}]] (summarize (:undo-changes theme-edit))))
             (await (step (dch/commit-changes theme-edit)))
             (t/is (= #{"Stable"} (:sets (get-theme)))))
           (let [page-edit (rename-history-page (data) page)]
             (await (step (dch/commit-changes page-edit)))
             (dotimes [_ 4]
               (await (step dwu/undo)))
             (t/is (= 4 (count (items))))
             (t/is (= -1 (index)))
             (t/is (= #{"Color/Old"} (:sets (get-theme))))
             (let [independent (peek (items))]
               (await (wait-for-token-history-saves store))
               (await (reconcile-token-route-history fixture other))
               (t/is (= [independent] (items)))
               (t/is (= -1 (index))))
             (t/is (= (tokens/get-id stable) (get-token-set-id (data) "Stable")))
             (await (check-token-route-replay fixture dwu/redo (:redo-changes page-edit)))
             (t/is (= 0 (index)))
             (t/is (= "Local page" (get-in (data) [:pages-index page :name])))
             (t/is (= #{"Color/Old"} (:sets (get-theme))))
             (await (check-token-route-replay fixture dwu/undo (:undo-changes page-edit)))
             (t/is (= -1 (index)))
             (t/is (= "Page" (get-in (data) [:pages-index page :name])))
             (t/is (= #{"Color/Old"} (:sets (get-theme))))
             (t/is (= brand-id (get-token-set-id (data) "Color/Old")))
             (t/is (nil? (get-token-set-id (data) "Color/Brand")))
             (t/is (= "Peer" (get-token-set-description (data) other))))))))))

(t/deftest ^:async websocket-reconciliation-skips-a-theme-edit-that-would-restore-a-missing-set
  (let [spacing       (tokens/make-token :name "spacing" :type :spacing :value "8px")
        brand         (tokens/add-token- (tokens/make-token-set :name "Color/Old") spacing)
        brand-id      (tokens/get-id brand)
        stable        (tokens/make-token-set :name "Stable")
        extra         (tokens/make-token-set :name "Extra")
        other         (tokens/make-token-set :name "Other")
        theme         (tokens/make-token-theme :name "Dark" :sets #{"Color/Old"})
        base          (-> (tokens/make-tokens-lib)
                          (tokens/add-set brand)
                          (tokens/add-set stable)
                          (tokens/add-set other)
                          (tokens/add-theme theme))
        first-import  (tokens/add-token base brand-id (assoc spacing :value "16px"))
        second-import (-> first-import
                          (tokens/add-set extra)
                          (tokens/add-theme (assoc theme :sets #{"Color/Old" "Extra"})))]
    (await
     (with-token-route-history
       false base
       (^:async fn [{:keys [store page data items index step] :as fixture}]
         (let [get-lib       #(:tokens-lib (data))
               get-theme     #(tokens/get-theme (get-lib) (:id theme))
               set-id        #(get-token-set-id (data) %)
               spacing-value #(:value (tokens/get-token-by-name (get-lib) "Color/Old" "spacing"))
               check-library (fn []
                               (t/is (= #{"Color/Old"} (:sets (get-theme))))
                               (t/is (= brand-id (set-id "Color/Old")))
                               (t/is (nil? (set-id "Color/Brand")))
                               (t/is (nil? (set-id "Extra")))
                               (t/is (= "8px" (spacing-value))))]
           (await (step (dch/commit-changes (import-token-library (data) first-import))))
           (await (step (dch/commit-changes
                         (pcb/rename-token-set (token-route-builder (data)) brand-id "Color/Brand"))))
           (t/is (= brand-id (set-id "Color/Brand")))
           ;; The skipped rename delegates Color/Old, but never touched Extra.
           (await (step (dch/commit-changes (import-token-library (data) second-import))))
           (t/is (= brand-id (set-id "Color/Old")))
           (t/is (= (tokens/get-id extra) (set-id "Extra")))
           (t/is (= "16px" (spacing-value)))
           (let [theme-edit (clo/generate-update-token-theme (token-route-builder (data))
                                                             (assoc (get-theme) :sets #{"Stable"}))
                 summarize  (fn [changes] (mapv (juxt :type #(get-in % [:attrs :sets])) changes))]
             (t/is (= [[:set-token-theme #{"Stable"}]] (summarize (:redo-changes theme-edit))))
             (t/is (= [[:set-token-theme #{"Color/Old" "Extra"}]] (summarize (:undo-changes theme-edit))))
             (await (step (dch/commit-changes theme-edit))))
           (let [page-edit (rename-history-page (data) page)]
             (await (step (dch/commit-changes page-edit)))
             (dotimes [_ 5]
               (await (step dwu/undo)))
             (t/is (= 5 (count (items))))
             (t/is (= -1 (index)))
             (check-library)
             (let [independent (peek (items))]
               (await (wait-for-token-history-saves store))
               (await (reconcile-token-route-history fixture other))
               (t/is (= [independent] (items)))
               (t/is (= -1 (index))))
             (await (check-token-route-replay fixture dwu/redo (:redo-changes page-edit)))
             (t/is (= 0 (index)))
             (t/is (= "Local page" (get-in (data) [:pages-index page :name])))
             (check-library)
             (await (check-token-route-replay fixture dwu/undo (:undo-changes page-edit)))
             (t/is (= -1 (index)))
             (t/is (= "Page" (get-in (data) [:pages-index page :name])))
             (check-library)
             (t/is (= "Peer" (get-token-set-description (data) other))))))))))

(defn- ^:async check-delete-set-history
  [newer?]
  (await
   (mock/with-mocks*
     {cf/flags #{}}
     (do
       (await
        (with-persistence
          (^:async fn [{:keys [store file-id requests requests$ response]}]
            (let [[page shape id theme-id] (repeatedly 4 uuid/next)
                  sub    (record-local-history store)
                  brand  (tokens/make-token-set :id id :name "Brand" :modified-at (ct/inst 12000))
                  theme  (tokens/make-token-theme :id theme-id :name "Dark" :external-id "dark"
                                                  :modified-at (ct/inst 13000))
                  file   #(get-in @store [:files file-id])
                  lib    #(get-in (file) [:data :tokens-lib])
                  got    #(tokens/get-theme (lib) theme-id)
                  items  #(get-in @store [:workspace-undo :items])
                  saves  #(filterv (comp #{:update-file-v2} first) @requests)]
              (try
                (open-versioned-file store file-id (uuid/next) page shape)
                (ptk/emit! store #(assoc-in % [:files file-id :data :tokens-lib]
                                            (tokens/add-set (tokens/make-tokens-lib) brand)))
                (ptk/emit! store (dch/commit-changes (token-theme-edit (:data (file)) theme)) ::dps/force-persist)
                (await (async/wait-for #(= 1 (count (saves))) "send the theme creation" {:signal requests$}))
                (rx/push! response (thp/save-response 5))
                (await (async/settle))
                (t/is (= theme (got)))
                (t/is (= 1 (count (items))))
                (t/is (empty? (pcm/pending-commits (:persistence @store) file-id 0)))
                (let [base    (file)
                      builder (token-set-edit (:data base) id nil)
                      saved   (with-redefs [ct/now (constantly (ct/inst 14000))]
                                (update base :data cpc/process-changes (:redo-changes builder)))
                      answer  (assoc-in (replacement-answer page shape 6) [:repair :changes]
                                        (replay/derive-resolved base saved))]
                  (ptk/emit! store (dch/commit-changes builder) ::dps/force-persist)
                  (await (async/wait-for #(= 2 (count (saves))) "send the set deletion" {:signal requests$}))
                  (t/is (= 2 (count (items))))
                  (t/is (some? (order/get-inline-repair answer)))
                  (rx/push! response answer)
                  (await (async/wait-for #(= :get-file (ffirst (rseq @requests))) "read the confirmed file"
                                         {:signal requests$}))
                  (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
                  (rx/push! response
                            (cond-> (assoc saved :revn (if newer? 8 7))
                              newer? (update :data cpc/process-changes
                                             (:redo-changes (token-theme-edit (:data saved)
                                                                              (assoc theme :description "Peer"))))))
                  (await (async/wait-for-store store #(= (if newer? 8 7) (:revn (file))) "install the confirmed file")))
                (t/is (= [:update-file-v2 :update-file-v2 :get-file] (mapv first @requests)))
                (t/is (= (if newer? 1 2) (count (items))))
                (when-not newer? (t/is (= theme (got))))
                (ptk/emit! store dwu/undo ::dps/force-persist)
                (await (async/wait-for #(= 3 (count (saves))) "save the restored set" {:signal requests$}))
                (t/is (= brand (tokens/get-set (lib) id)))
                (rx/push! response (thp/save-response (:revn (file))))
                (await (async/settle))
                (ptk/emit! store dwu/undo ::dps/force-persist)
                (await (async/settle))
                (if newer?
                  (do
                    (t/is (= "Peer" (:description (got))))
                    (t/is (= 3 (count (saves)))))
                  (do
                    (t/is (nil? (got)))
                    (t/is (= 4 (count (saves))))))
                (t/is (= brand (tokens/get-set (lib) id)))
                (finally (rx/dispose! sub)))))))))))

(t/deftest ^:async deleting-a-set-keeps-a-confirmed-independent-theme-action
  (await (check-delete-set-history false)))

(t/deftest ^:async a-later-peer-theme-edit-still-invalidates-the-independent-theme-action
  (await (check-delete-set-history true)))

(defn- apply-received-redo
  [file changes date]
  (cpc/process-file-changes file (cpc/flatten-commit-redo [{:redo-changes changes :received-at date}])))

(defn- ^:async check-referenced-set-clock
  [{:keys [rename predecessor effect repair-theme peer-content pending bad-proof]}]
  (await
   (mock/with-mocks*
     {cf/flags #{}
      ct/now (constantly (ct/inst 13000))}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id requests requests$ response] :as fixture}]
          (let [[page shape peer] (repeatedly 3 uuid/next)
                sub       (record-local-history store)
                brand     (tokens/make-token-set :name "Brand" :modified-at (ct/inst 12000))
                theme     (tokens/make-token-theme :name "Dark" :sets #{"Brand"} :modified-at (ct/inst 13000))
                other     (tokens/make-token-theme :name "Light" :modified-at (ct/inst 13000))
                lib       (-> (tokens/make-tokens-lib) (tokens/add-set brand)
                              (tokens/add-theme theme) (tokens/add-theme other))
                file      #(get-in @store [:files file-id])
                get-lib   #(get-in (file) [:data :tokens-lib])
                get-theme #(tokens/get-theme (get-lib) (:id theme))
                items     #(get-in @store [:workspace-undo :items])
                date      (ct/inst 14000)]
            (try
              (open-versioned-file store file-id (uuid/next) page shape)
              (ptk/emit! store #(assoc-in % [:files file-id :data :tokens-lib] lib))
              (await (save-history-step fixture
                                        (dch/commit-changes
                                         (token-theme-edit (:data (file)) (assoc theme :description "Local")))))
              (when repair-theme
                (await (save-history-step fixture
                                          (dch/commit-changes
                                           (token-theme-edit (:data (file)) (assoc other :description "Other local"))))))
              (when effect
                (t/is (get-in @store [:persistence :file-order file-id :incremental-base])
                      "an ordinary acknowledgement extends the proved incremental base"))
              (let [description (first (items))
                    unrelated   (when repair-theme (peek (items)))
                    base        (file)
                    sent        (:revn base)
                    prefix      (when (= :prefix predecessor)
                                  (token-theme-edit (:data base) (assoc other :description "Earlier edit")))
                    builder     (if rename
                                  (pcb/rename-token-set (token-route-builder (:data base)) (tokens/get-id brand) "Renamed")
                                  (token-set-edit (:data base) (tokens/get-id brand) nil))
                    changes     (:redo-changes builder)
                    prior       (when predecessor
                                  (revision-row file-id (inc sent) peer
                                                (if (#{:membership :prefix} predecessor)
                                                  (:redo-changes
                                                   (token-theme-edit (:data base) (assoc other :sets #{"Brand"})))
                                                  [{:type :mod-page :id page :name "Peer page"}])))
                    pre-edit    (if prior (:revn prior) sent)
                    server-base (cond-> (assoc base :revn pre-edit)
                                  prior (update :data cpc/process-changes (:changes prior)))
                    saved       (binding [ct/*change-instant* date]
                                  (cond-> (apply-received-redo server-base
                                                               (into (vec (:redo-changes prefix)) changes) date)
                                    repair-theme
                                    (update-in [:data :tokens-lib] tokens/update-theme
                                               (:id other) #(assoc % :modified-at date))
                                    peer-content
                                    (update-in [:data :tokens-lib] tokens/update-theme
                                               (:id theme) #(assoc % :description "Peer"))))
                    answer      (cond-> (assoc (thp/save-response pre-edit)
                                               :recovery (if (and prior (not prefix))
                                                           (thp/recovery :reload sent [prior])
                                                           {:mode (if effect :none :reload)}))
                                  (not effect) (assoc :received-at date))
                    answer      (if effect
                                  (assoc answer :repair
                                         (assoc (select-keys (peek (:written answer)) [:id :revn])
                                                :position :replace-edit
                                                :changes (replay/derive-resolved server-base saved)))
                                  answer)
                    n           (count (editor-saves requests))]
                (when prefix
                  (ptk/emit! store (dch/commit-changes (assoc prefix :save-undo? false)))
                  (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                               "buffer an earlier token definition edit"))
                  (ptk/emit! store (dps/apply-remote-message (file-message file-id peer prior) nil))
                  (await (async/wait-for-store store #(= pre-edit (:revn (file)))
                                               "rebase the earlier edit before capturing set membership")))
                (ptk/emit! store (dch/commit-changes builder) ::dps/force-persist)
                (await (async/wait-for #(= (inc n) (count (editor-saves requests)))
                                       "send the set edit" {:signal requests$}))
                (t/is (= changes (-> (editor-saves requests) peek :commits peek :changes)))
                (when effect
                  (t/is (some? (order/get-inline-repair answer))))
                (when bad-proof
                  (let [id (-> (editor-saves requests) peek :commits first :commit-id)]
                    (ptk/emit! store
                               #(update-in % [:persistence :index id :commits 0]
                                           (fn [commit]
                                             (if (= :absent bad-proof)
                                               (dissoc commit :set-clock-proof)
                                               (assoc-in commit [:set-clock-proof :edits 0 :ordinal] -1)))))))
                (when (and prior (not prefix))
                  (ptk/emit! store (dps/apply-remote-message (file-message file-id peer prior) nil))
                  (await (async/wait-for-store store #(= pre-edit (:revn (file))) "install the peer revision")))
                (when pending
                  (ptk/emit! store
                             (dch/commit-changes {:redo-changes [{:type :mod-page :id page :name "Pending"}]
                                                  :undo-changes [{:type :mod-page :id page :name "Page"}]
                                                  :save-undo? false})
                             ::dps/force-persist)
                  (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :queue])))
                                               "queue the later page edit without a leaf inverse proof")))
                (rx/push! response answer)
                (await (async/wait-for #(= :get-file (ffirst (rseq @requests))) "read the confirmed file"
                                       {:signal requests$}))
                (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
                (t/is (= pre-edit (:revn (file))))
                (rx/push! response (assoc saved :revn (inc pre-edit)))
                (await (async/wait-for-store store #(= (inc pre-edit) (:revn (file))) "install the server's date"))
                (t/is (= date (:modified-at (get-theme))))
                (t/is (= (if rename #{"Renamed"} #{}) (:sets (get-theme))))
                (when pending
                  (t/is (= "Pending" (get-in (file) [:data :pages-index page :name])))
                  (await (async/wait-for #(= (+ n 2) (count (editor-saves requests)))
                                         "save the later page edit separately" {:signal requests$}))
                  (rx/push! response (thp/save-response (:revn (file)))))
                (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                             "finish the confirmed saves"))
                (if (or bad-proof peer-content (#{:membership :prefix} predecessor))
                  (t/is (not-any? #(= (:history-id description) (:history-id %)) (items)))
                  (do
                    (t/is (= 2 (count (items))))
                    (t/is (= (:history-id description) (:history-id (first (items)))))
                    (when repair-theme
                      (t/is (not-any? #(= (:history-id unrelated) (:history-id %)) (items))))
                    (when (= 2 (count (items)))
                      (if rename
                        ;; Undo itself renames the set back. Its pre-redo
                        ;; memberships must also be captured on preparation.
                        (let [base  (file)
                              n     (count (editor-saves requests))
                              date  (ct/inst 15000)
                              saved (apply-received-redo base (:undo-changes builder) date)]
                          (ptk/emit! store dwu/undo ::dps/force-persist)
                          (await (async/wait-for #(= (inc n) (count (editor-saves requests)))
                                                 "send the reverse set rename" {:signal requests$}))
                          (t/is (= (:undo-changes builder)
                                   (-> (editor-saves requests) peek :commits first :changes)))
                          (rx/push! response (assoc (thp/save-response (:revn base))
                                                    :received-at date
                                                    :recovery {:mode :reload}))
                          (await (async/wait-for #(= :get-file (ffirst (rseq @requests)))
                                                 "read the confirmed reverse rename" {:signal requests$}))
                          (rx/push! response (update saved :revn inc))
                          (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                                       "finish the reverse rename"))
                          (t/is (= date (:modified-at (get-theme))))
                          (t/is (= 2 (count (items)))))
                        (t/is (= (:undo-changes builder) (await (save-history-step fixture dwu/undo)))))
                      (t/is (= "Brand" (tokens/get-name (tokens/get-set (get-lib) (tokens/get-id brand)))))
                      ;; Undo of a deletion restores the set, not the references.
                      (t/is (= (if rename #{"Brand"} #{}) (:sets (get-theme))))
                      (await (save-history-step fixture dwu/undo))
                      (t/is (= theme (get-theme)))
                      (await (save-history-step fixture dwu/redo))
                      (t/is (= (assoc theme :description "Local") (get-theme)))))))
              (finally (rx/dispose! sub))))))))))

(t/deftest ^:async deleting-a-referenced-set-keeps-theme-description-history-after-an-effective-ack
  (await (check-referenced-set-clock {:effect true :pending true})))

(t/deftest ^:async renaming-a-referenced-set-keeps-theme-history-after-a-dated-reload
  (await (check-referenced-set-clock {:rename true :predecessor :page})))

(t/deftest ^:async a-set-edit-does-not-attribute-the-date-of-an-unrelated-theme
  (await (check-referenced-set-clock {:effect true :repair-theme true})))

(t/deftest ^:async a-set-edit-does-not-protect-different-theme-content
  (await (check-referenced-set-clock {:peer-content true})))

(t/deftest ^:async a-peer-membership-edit-invalidates-the-captured-set-clock
  (await (check-referenced-set-clock {:predecessor :membership})))

(t/deftest ^:async a-set-clock-capture-cannot-trust-an-earlier-token-edit-rebased-over-peer-membership
  (await (check-referenced-set-clock {:predecessor :prefix})))

(t/deftest ^:async an-absent-set-clock-proof-cannot-protect-theme-history
  (await (check-referenced-set-clock {:bad-proof :absent})))

(t/deftest ^:async a-set-clock-proof-for-an-invalid-redo-position-cannot-protect-theme-history
  (await (check-referenced-set-clock {:bad-proof :ordinal})))

(t/deftest ^:async a-rejected-set-edit-cannot-prove-a-theme-date-in-the-accepted-save
  (await
   (mock/with-mocks*
     {cf/flags #{}
      ct/now (constantly (ct/inst 13000))}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id requests requests$ response] :as fixture}]
          (let [[page shape peer] (repeatedly 3 uuid/next)
                sub   (record-local-history store)
                brand (tokens/make-token-set :name "Brand")
                theme (tokens/make-token-theme :name "Dark" :sets #{"Brand"})
                lib   (-> (tokens/make-tokens-lib) (tokens/add-set brand) (tokens/add-theme theme))
                file  #(get-in @store [:files file-id])
                date  (ct/inst 14000)]
            (try
              (open-versioned-file store file-id (uuid/next) page shape)
              (ptk/emit! store #(assoc-in % [:files file-id :data :tokens-lib] lib))
              (await (save-history-step fixture
                                        (dch/commit-changes
                                         (token-theme-edit (:data (file)) (assoc theme :description "Local")))))
              (let [base     (file)
                    sent     (:revn base)
                    accepted (checked-rename file-id page shape "Original" "Accepted")
                    rejected (-> (token-route-builder (:data base))
                                 (pcb/rename-token-set (tokens/get-id brand) "Temporary")
                                 (pcb/rename-token-set (tokens/get-id brand) "Brand")
                                 (dch/commit-changes))
                    peer-row (revision-row file-id (inc sent) peer [{:type :mod-page :id page :name "Peer page"}])
                    saved    (binding [ct/*change-instant* date]
                               (-> base
                                   (assoc :revn (+ sent 2))
                                   (update :data cpc/process-changes
                                           (into (:changes peer-row) (:redo-changes @accepted)))
                                   (update-in [:data :tokens-lib] tokens/update-theme
                                              (:id theme) #(assoc % :modified-at date))))]
                (ptk/emit! store accepted rejected ::dps/force-persist)
                (await (async/wait-for #(= 2 (count (editor-saves requests))) "send the accepted and rejected edits"
                                       {:signal requests$}))
                (let [[accepted-change rejected-change] (-> (editor-saves requests) peek :commits)]
                  (t/is (= (:id @accepted) (:commit-id accepted-change)))
                  (t/is (= 2 (count (:changes rejected-change))))
                  (ptk/emit! store (dps/apply-remote-message (file-message file-id peer peer-row) nil))
                  (await (async/wait-for-store store #(= (inc sent) (:revn (file))) "install the confirmed predecessor"))
                  (rx/push! response (assoc (thp/partial-rejection (inc sent) (:commit-id rejected-change))
                                            :received-at date :recovery (thp/recovery :reload sent [peer-row]))))
                (await (async/wait-for #(= :get-file (ffirst (rseq @requests))) "read the partially accepted save"
                                       {:signal requests$}))
                (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
                (rx/push! response saved)
                (await (async/wait-for-store store #(= (+ sent 2) (:revn (file))) "install the partially accepted save"))
                (t/is (= "Accepted" (thp/shape-name store file-id page shape)))
                (t/is (= ["Local" #{"Brand"} date]
                         ((juxt :description :sets :modified-at)
                          (tokens/get-theme (get-in (file) [:data :tokens-lib]) (:id theme)))))
                (t/is (empty? (get-in @store [:workspace-undo :items])))
                (t/is (= [:update-file-v2 :update-file-v2 :get-file] (mapv first @requests))))
              (finally (rx/dispose! sub))))))))))

(defn- ^:async check-generated-clock
  [kind newer?]
  (await
   (mock/with-mocks*
     {cf/flags #{}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response]}]
          (let [[page shape id] (repeatedly 3 uuid/next)
                sub       (record-local-history store)
                token?    (= :token-set kind)
                change    (if token?
                            {:type :set-token-set :id id :attrs {:id id :name "Brand"}}
                            {:type :add-component :id id :name "Brand" :path ""
                             :main-instance-id shape :main-instance-page page})
                inverse   (if token? (assoc change :attrs nil) {:type :del-component :id id :skip-undelete? true})
                initial   (cond-> (thp/file-data page shape "Original")
                            token? (assoc :tokens-lib (tokens/make-tokens-lib)))
                saved     (cpc/process-changes initial [change])
                timestamp (ct/inst 123456789)
                saved     (if token?
                            (assoc saved :tokens-lib
                                   (tokens/add-set (:tokens-lib initial)
                                                   (tokens/make-token-set :id id :name "Brand" :modified-at timestamp)))
                            (assoc-in saved [:components id :modified-at] timestamp))
                file      {:id file-id :vern 0 :revn 5 :data initial}
                effect    (replay/derive-resolved file (assoc file :data saved))
                answer    (assoc-in (replacement-answer page shape 5) [:repair :changes] effect)
                get-data  #(get-in @store [:files file-id :data])]
            (try
              (open-versioned-file store file-id (uuid/next) page shape)
              (ptk/emit! store #(assoc-in % [:files file-id :data] initial)
                         (dch/commit-changes {:redo-changes [change] :undo-changes [inverse]}) ::dps/force-persist)
              (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests)
                                     "save the library definition" {:signal requests$}))
              (t/is (= 1 (count (get-in @store [:workspace-undo :items]))))
              (t/is (some? (order/get-inline-repair answer)))
              (ptk/emit! store (checked-rename file-id page shape "Original" "Buffered"))
              (rx/push! response answer)
              (await (async/settle))
              (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))
              (rx/push! response (assoc file :revn (if newer? 7 6)
                                        :data (cond-> saved newer? (assoc-in [:components id :name] "Peer"))))
              (await (async/settle))
              (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))
              (t/is (= "Buffered" (thp/shape-name store file-id page shape)))
              (t/is (= timestamp (if token?
                                   (tokens/get-modified-at (tokens/get-set (:tokens-lib (get-data)) id))
                                   (get-in (get-data) [:components id :modified-at]))))
              (ptk/emit! store dwu/undo)
              (await (async/settle))
              (cond
                newer? (t/is (= "Peer" (get-in (get-data) [:components id :name])))
                token? (t/is (nil? (tokens/get-set (:tokens-lib (get-data)) id)))
                :else (t/is (nil? (get-in (get-data) [:components id]))))
              (finally
                (rx/dispose! sub))))))))))

(t/deftest ^:async a-confirmed-component-clock-keeps-its-own-undo
  (await (check-generated-clock :component false)))

(t/deftest ^:async a-confirmed-token-set-clock-keeps-its-own-undo
  (await (check-generated-clock :token-set false)))

(t/deftest ^:async a-newer-read-cannot-attribute-a-peer-component-edit-to-the-author
  (await (check-generated-clock :component true)))

(defn- ^:async check-asset-clock
  [kind read-kind & [without-effect? predecessor timers]]
  (await
   (mock/with-mocks*
     {cf/flags (if predecessor #{:file-catch-up} #{})}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response] :as fixture}]
          (let [[page shape id other-id] (repeatedly 4 uuid/next)
                history (record-local-history store)
                section (case kind :color :colors :typography :typographies (:component :annotation) :components)
                record  (case kind
                          :color {:id id :name "Ink" :color "#111111"}
                          :typography (typography/make-typography {:id id})
                          (:component :annotation) {:id id :name "Brand" :path ""
                                                    :main-instance-id shape :main-instance-page page})
                change  (case kind
                          :color {:type :add-color :color record}
                          :typography {:type :add-typography :typography record}
                          :component (assoc record :type :add-component)
                          :annotation (assoc record :type :mod-component :annotation "Local"))
                inverse (case kind
                          :color {:type :del-color :id id}
                          :typography {:type :del-typography :id id}
                          :component {:type :del-component :id id :skip-undelete? true}
                          :annotation (assoc change :annotation nil))
                path    [section id]
                receipt (ct/inst 123455789)
                date    (ct/inst 123456789)
                initial (cond-> (thp/file-data page shape "Original")
                          (= kind :annotation) (assoc-in path (assoc record :modified-at (ct/inst (- (inst-ms receipt) 1000)))))
                file    {:id file-id :vern 0 :revn 5 :data initial}
                saved   (assoc-in initial path (cond-> (assoc record :modified-at date)
                                                 (= kind :annotation) (assoc :annotation "Local")))
                proof   (if (= :other read-kind)
                          (assoc-in initial [section other-id] (assoc record :id other-id :modified-at date))
                          saved)
                peer    (uuid/next)
                row     (when predecessor
                          (revision-row file-id 6 peer [{:type :mod-page :id page :name "Peer page"}]))
                pre-edit (if row 6 5)
                effect  (replay/derive-resolved file (assoc file :data proof))
                answer  (cond-> (assoc-in (replacement-answer page shape pre-edit) [:repair :changes] effect)
                          without-effect? (-> (dissoc :repair)
                                              (assoc :received-at receipt :recovery {:mode :reload}))
                          row (assoc :recovery (thp/recovery :reload 5 [row])))
                head    (+ pre-edit (if (= :newer read-kind) 2 1))
                read    (cond-> saved
                          row (cpc/process-changes (:changes row))
                          (= :peer read-kind) (assoc-in (conj path :name) "Peer"))
                asset   #(get-in @store (into [:files file-id :data] path))
                revn    #(get-in @store [:files file-id :revn])
                items   #(get-in @store [:workspace-undo :items])]
            (try
              (open-versioned-file store file-id (uuid/next) page shape)
              (ptk/emit! store #(assoc-in % [:files file-id :data] initial)
                         (dch/commit-changes {:redo-changes [change] :undo-changes [inverse]})
                         ::dps/force-persist)
              (await (async/wait-for #(= 1 (count (editor-saves requests)))
                                     "save the asset" {:signal requests$}))
              (t/is (= 1 (count (items))))
              (t/is (= (not without-effect?) (some? (order/get-inline-repair answer))))
              (when (#{:before :different} predecessor)
                (let [delta (cond-> row (= :different predecessor) (assoc :id (uuid/next)))]
                  (ptk/emit! store (dps/apply-remote-message (file-message file-id peer delta) nil))
                  (await (async/wait-for-store store #(= 6 (revn)) "install the predecessor before the acknowledgement"))))
              (ptk/emit! store (checked-rename file-id page shape "Original" "Buffered"))
              (rx/push! response answer)
              (await (async/wait-for #(= :get-file (ffirst (rseq @requests)))
                                     "read the confirmed file" {:signal requests$}))
              (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
              (when timers
                (t/is (empty? @timers)))
              (t/is (= (if (#{:before :different} predecessor) 6 5) (revn)))
              (t/is (not (empty? (get-in @store [:persistence :queue]))))
              (t/is (not= date (:modified-at (asset))) "the acknowledgement did not install the server result")
              (when (= :after predecessor)
                (ptk/emit! store (dps/apply-remote-message (file-message file-id peer row) nil))
                (await (async/settle)))
              (rx/push! response (cond-> (assoc file :revn head :data read)
                                   (not= :missing-date read-kind)
                                   (assoc :modified-at (if (= :metadata-change read-kind)
                                                         (ct/inst (+ (inst-ms date) 1000))
                                                         date))))
              (await (async/wait-for-store store #(= head (get-in @store [:files file-id :revn]))
                                           "install the confirmed file"))
              (t/is (= "Buffered" (thp/shape-name store file-id page shape)))
              (t/is (= (get-in read path) (asset)))
              (t/is (= 1 (count (editor-saves requests))))
              (cond
                (and (= :exact read-kind) (not (#{:after :different} predecessor)))
                (do
                  (t/is (= 1 (count (items))))
                  (when (seq (items))
                    (let [undo (await (save-history-step fixture dwu/undo))]
                      (t/is (= [inverse] (filterv #(= (:type inverse) (:type %)) undo)))
                      (t/is (nil? (asset))))
                    (let [redo (await (save-history-step fixture dwu/redo))]
                      (t/is (= [change] redo))
                      (t/is (= record (dissoc (asset) :modified-at))))))

                (= :unattributed read-kind)
                (do
                  ;; The annotation does not depend on the component date.
                  ;; Its inverse must not overwrite the file read's date.
                  (t/is (= 1 (count (items))))
                  (let [undo (await (save-history-step fixture dwu/undo))]
                    (t/is (= [(thp/rename page shape "Buffered") inverse] undo))
                    (t/is (= date (:modified-at (asset))))
                    (t/is (not (contains? (asset) :annotation)))))

                :else
                (do
                  (t/is (empty? (items)))
                  (ptk/emit! store dwu/undo)
                  (await (async/settle))
                  (t/is (= 1 (count (editor-saves requests))))
                  (t/is (= (get-in read path) (asset)))))
              (finally (rx/dispose! history))))))))))

(defn- ^:async check-dated-reload
  [predecessor]
  (let [timers (atom [])
        timer  rx/timer]
    (await
     (mock/with-mocks*
       {rx/timer (mock/stub (fn [ms]
                              (if (= ms @#'dps/unseen-changes-timeout-ms)
                                (do (swap! timers conj ms) (rx/subject))
                                (timer ms))))}
       (await (check-asset-clock :color :exact true predecessor timers))))))

(t/deftest ^:async a-confirmed-color-clock-keeps-its-own-undo-and-redo
  (await (check-asset-clock :color :exact)))

(t/deftest ^:async a-confirmed-color-clock-keeps-its-own-undo-without-an-inline-effect
  (await (check-asset-clock :color :exact true)))

(t/deftest ^:async a-confirmed-typography-clock-keeps-its-own-undo-without-an-inline-effect
  (await (check-asset-clock :typography :exact true)))

(t/deftest ^:async a-confirmed-component-clock-keeps-its-own-undo-without-an-inline-effect
  (await (check-asset-clock :component :exact true)))

(t/deftest ^:async an-absent-file-date-cannot-prove-a-resource-clock
  (await (check-asset-clock :color :missing-date true)))

(t/deftest ^:async a-metadata-write-at-the-same-revision-cannot-prove-a-resource-clock
  (await (check-asset-clock :color :metadata-change true)))

(t/deftest ^:async an-annotation-undo-does-not-overwrite-an-unattributed-component-clock
  (await (check-asset-clock :annotation :unattributed true)))

(t/deftest ^:async a-dated-reload-with-installed-predecessors-reads-before-settling
  (await (check-dated-reload :before)))

(t/deftest ^:async a-predecessor-arriving-during-the-read-cannot-prove-the-received-clock
  (await (check-dated-reload :after)))

(t/deftest ^:async a-different-installed-predecessor-cannot-prove-the-received-clock
  (await (check-dated-reload :different)))

(t/deftest ^:async a-later-read-cannot-use-the-received-color-clock
  (await (check-asset-clock :color :newer true)))

(t/deftest ^:async a-confirmed-typography-clock-keeps-its-own-undo-and-redo
  (await (check-asset-clock :typography :exact)))

(t/deftest ^:async a-confirmed-color-clock-does-not-cover-a-peer-value
  (await (check-asset-clock :color :peer)))

(t/deftest ^:async a-confirmed-clock-for-another-color-is-not-proof
  (await (check-asset-clock :color :other)))

(t/deftest ^:async a-later-read-cannot-use-the-confirmed-color-clock
  (await (check-asset-clock :color :newer)))

(t/deftest ^:async a-replacement-removes-the-optimistic-edit-but-keeps-the-buffer
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [page    (uuid/next)
             id      (uuid/next)
             answer  (replacement-answer page id 5)
             applied (atom [])]
         (open-versioned-file store file-id (uuid/next) page id)
         (ptk/emit! store (checked-rename file-id page id "Original" "Mine") ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "send the first edit" {:signal requests$}))
         (ptk/emit! store (checked-rename file-id page id "Mine" "Later"))
         (->> (ptk/input-stream store)
              (rx/filter (ptk/type? ::dch/rebase-commits))
              (rx/take 1)
              (rx/subs! #(reset! applied (:changes @%))))
         (rx/push! response answer)
         (await (async/settle))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (t/is (= (get-in answer [:repair :id])
                  (get-in @store [:persistence :file-order file-id :seen 6])))
         (t/is (= ["Mine" "Original" "Final" "Later"]
                  (mapv #(or (get-in % [:set :name]) (some :val (:operations %))) @applied)))
         (t/is (= "Later" (thp/shape-name store file-id page id)))
         (t/is (= 1 (count (get-in @store [:persistence :buffer])))))))))

(t/deftest ^:async server-normalization-settles-without-reading-the-file
  (await
   (mock/with-mocks*
     {cf/flags #{}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response] :as fixture}]
          (let [page (uuid/next)
                id   (uuid/next)
                file #(get-in @store [:files file-id])]
            (open-versioned-file store file-id (uuid/next) page id)
            (await (save-history-step fixture (checked-rename file-id page id "Original" "First")))
            (t/is (get-in @store [:persistence :file-order file-id :incremental-base]))
            (ptk/emit! store #(assoc-in % [:files file-id :data :plugin-data] nil))
            (let [before (file)
                  edit   (checked-rename file-id page id "First" "Saved")
                  after  (-> (cpc/process-file-changes before (:redo-changes @edit))
                             (update :data dissoc :plugin-data))
                  answer (assoc-in (replacement-answer page id 6) [:repair :changes]
                                   (replay/derive-resolved before after))]
              (ptk/emit! store edit ::dps/force-persist)
              (await (async/wait-for #(= 2 (count (editor-saves requests))) "send the edit"
                                     {:signal requests$}))
              (t/is (contains? (:data (file)) :plugin-data))
              (rx/push! response answer)
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "settle the save without a file read"))
              (t/is (= [:update-file-v2 :update-file-v2] (mapv first @requests)))
              (t/is (= (:data after) (:data (file))))
              (t/is (= 7 (:revn (file))))
              (t/is (not-any? #(= dps/file-repaired-tag (:tag %)) (ntf/get-notifications @store)))))))))))

(t/deftest a-no-effect-ack-requires-an-accepted-prefix-and-no-own-row
  (let [accepted (uuid/next)
        rejected (uuid/next)
        params   {:revn 0 :vern 0 :commits [{:commit-id accepted :changes [{}]}
                                            {:commit-id rejected :changes [{}]}]}
        partial  (assoc (thp/rejection rejected) :accepted-no-effect true)]
    (t/is (order/valid-save-response? params partial))
    (t/is (order/valid-save-response? params (dissoc partial :rejected)))
    (t/is (not (order/valid-save-response? params (dissoc partial :accepted-no-effect))))
    (t/is (not (order/valid-save-response? params (assoc partial :accepted-no-effect false))))
    (t/is (not (order/valid-save-response?
                params (assoc (thp/rejection accepted rejected) :accepted-no-effect true))))
    (t/is (not (order/valid-save-response?
                params (assoc partial :written (:written (thp/save-response 0))))))
    (t/is (not (order/valid-save-response? params (assoc partial :repair {}))))
    (t/is (not (order/valid-save-response? params (assoc partial :media-relinked true))))))

(t/deftest ^:async a-no-effect-ack-removes-the-optimistic-prefix-without-a-file-read
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response answers]}]
       (let [page   (uuid/next)
             id     (uuid/next)
             edit   (checked-rename file-id page id "Original" "Optimistic")
             answer {:revn 5 :vern 0 :written [] :accepted-no-effect true :recovery {:mode :none}}]
         (open-versioned-file store file-id (uuid/next) page id)
         (ptk/emit! store edit ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "send the optimistic edit" {:signal requests$}))
         (t/is (= "Optimistic" (thp/shape-name store file-id page id)))
         (await (thp/answer! response answers answer))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "settle the no-effect acknowledgement"))
         (t/is (= "Original" (thp/shape-name store file-id page id)))
         (t/is (= 5 (get-in @store [:files file-id :revn])))
         (t/is (= 5 (get-in @store [:persistence :file-order file-id :through])))
         (t/is (empty? (get-in @store [:persistence :saved])))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

(t/deftest ^:async an-accepted-no-effect-prefix-is-undone-after-its-rejected-suffix
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response answers]}]
       (let [page     (uuid/next)
             id       (uuid/next)
             accepted (checked-rename file-id page id "Original" "Optimistic")
             rejected (checked-rename file-id page id "Optimistic" "Rejected")
             answer   (assoc (thp/rejection (:id @rejected)) :revn 5 :accepted-no-effect true)]
         (open-versioned-file store file-id (uuid/next) page id)
         (ptk/emit! store accepted rejected ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "send both edits" {:signal requests$}))
         (t/is (= "Rejected" (thp/shape-name store file-id page id)))
         (await (thp/answer! response answers answer))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "settle the prefix without a saved edit"))
         (t/is (= "Original" (thp/shape-name store file-id page id)))
         (t/is (= 5 (get-in @store [:files file-id :revn])))
         (t/is (empty? (get-in @store [:persistence :saved])))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

(t/deftest replacement-evidence-needs-one-resolved-edit-and-uses-the-save-version
  (let [answer (assoc (replacement-answer (uuid/next) (uuid/next) 5) :vern 1)
        row    (assoc (:repair answer) :vern 1)]
    (t/is (= row (order/get-inline-repair answer)))
    (t/is (order/replacement-current? (order/loaded 1 5) row))
    (t/is (not (order/replacement-current? (order/loaded 0 5) row)))
    (t/is (nil? (order/get-inline-repair (assoc-in answer [:repair :vern] 1))))
    (t/is (nil? (order/get-inline-repair (assoc-in answer [:repair :revn] 7))))
    (t/is (nil? (order/get-inline-repair (assoc-in answer [:repair :changes] []))))
    (t/is (nil? (order/get-inline-repair (assoc answer :written []))))
    (t/is (nil? (order/get-inline-repair (update answer :written conj {:kind :repair}))))
    (t/is (nil? (order/get-inline-repair (assoc-in answer [:repair :repaired] false))))))

(t/deftest ^:async a-rejected-suffix-is-removed-before-replacing-the-accepted-prefix
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [page     (uuid/next)
             id       (uuid/next)
             accepted (checked-rename file-id page id "Original" "Mine")
             rejected (checked-rename file-id page id "Mine" "Rejected")
             answer   (thp/partial-rejection 5 (:id @rejected))
             edit     (peek (:written answer))
             effect   (assoc (:repair (replacement-answer page id 5)) :id (:id edit))]
         (open-versioned-file store file-id (uuid/next) page id)
         (ptk/emit! store accepted rejected ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "send both edits" {:signal requests$}))
         (t/is (= "Rejected" (thp/shape-name store file-id page id)))
         (rx/push! response (assoc answer :repair effect))
         (await (async/settle))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (t/is (= "Final" (thp/shape-name store file-id page id)))
         (t/is (= :saved (get-in @store [:persistence :status])))
         (t/is (= (:id edit) (get-in @store [:persistence :file-order file-id :seen 6]))))))))

(t/deftest ^:async an-actual-repair-in-a-replacement-notifies-after-installation
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [page   (uuid/next)
             id     (uuid/next)
             answer (assoc-in (replacement-answer page id 5) [:repair :repaired] true)]
         (open-versioned-file store file-id (uuid/next) page id)
         (ptk/emit! store (checked-rename file-id page id "Original" "Mine") ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "send the edit" {:signal requests$}))
         (rx/push! response answer)
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "settle the repaired save"))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (t/is (= "Final" (thp/shape-name store file-id page id)))
         (t/is (some #(= dps/file-repaired-tag (:tag %)) (ntf/get-notifications @store))))))))

(defn- ^:async check-unusable-effect
  [alter-answer]
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [page (uuid/next)
             id   (uuid/next)]
         (open-versioned-file store file-id (uuid/next) page id)
         (ptk/emit! store (checked-rename file-id page id "Original" "Mine") ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "send the edit" {:signal requests$}))
         (rx/push! response (alter-answer (replacement-answer page id 5)))
         (await (async/wait-for #(= 2 (count @requests)) "read the confirmed state" {:signal requests$}))
         (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
         (t/is (= "Mine" (thp/shape-name store file-id page id)))
         (rx/push! response {:id file-id :vern 0 :revn 6 :data (thp/file-data page id "Read")})
         (await (async/settle))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))
         (t/is (= "Read" (thp/shape-name store file-id page id)))
         (t/is (= :saved (get-in @store [:persistence :status]))))))))

(t/deftest ^:async an-inconsistent-replacement-does-not-retry-the-confirmed-post
  (await (check-unusable-effect #(assoc-in % [:repair :id] (uuid/next)))))

(t/deftest ^:async a-dated-reload-without-a-replacement-does-not-retry-the-confirmed-post
  (await (check-unusable-effect #(-> (dissoc % :repair)
                                     (assoc :received-at (ct/inst 123456789)
                                            :recovery {:mode :reload})))))

(t/deftest ^:async an-oversized-replacement-does-not-retry-the-confirmed-post
  (await (check-unusable-effect #(assoc-in % [:repair :changes 0 :set :name]
                                           (.repeat "a" (* 16 1024 1024))))))

(t/deftest ^:async a-replacement-that-cannot-be-applied-does-not-retry-the-confirmed-post
  (await (check-unusable-effect #(assoc-in % [:repair :changes 0 :id] (uuid/next)))))

(defn- ^:async install-after-predecessor
  [live]
  (let [timer (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{:file-catch-up}
        rx/timer (mock/stub (fn [ms]
                              (if (= ms @#'dps/unseen-changes-timeout-ms) timer (rx/subject))))}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$ response]}]
            (let [page    (uuid/next)
                  id      (uuid/next)
                  prior   (system-row page id 6)
                  answer  (-> (replacement-answer page id 6)
                              (assoc :media-relinked true :recovery (thp/recovery :catch-up 5 [prior])))
                  message (system-message file-id prior)
                  own     (select-keys (:repair answer) [:id :revn])
                  saved   (atom [])]
              (open-versioned-file store file-id (uuid/next) page id)
              (->> (ptk/input-stream store)
                   (rx/filter (ptk/type? ::dps/commit-persisted))
                   (rx/subs! #(swap! saved conj (:id @%))))
              (ptk/emit! store (checked-rename file-id page id "Original" "Mine") ::dps/force-persist)
              (await (async/wait-for #(seq @requests) "send the edit" {:signal requests$}))
              (when live (ptk/emit! store (dps/apply-remote-message message nil)))
              (rx/push! response answer)
              (await (async/settle))
              (when-not live
                (rx/push! timer :tick)
                (await (async/settle))
                (t/is (= [:get-file-changes {:file-id file-id :vern 0 :since 5 :until 6
                                             :expected-next-revision-id (:id own)}]
                         (second @requests)))
                (rx/push! response {:vern 0 :head 7 :through 6 :rows [prior]})
                (await (async/settle)))
              (ptk/emit! store (dps/apply-remote-message message nil))
              (await (async/settle))
              (t/is (= (cond-> [:update-file-v2] (not live) (conj :get-file-changes))
                       (mapv first @requests)))
              (t/is (= {6 (:id prior) 7 (:id own)} (get-in @store [:persistence :file-order file-id :seen])))
              (t/is (= "Final" (thp/shape-name store file-id page id)))
              (t/is (= {:stroke-color "Blue"} (thp/shape-attr store file-id page id :applied-tokens)))
              (t/is (= 1 (count @saved)))))))))))

(t/deftest ^:async an-effective-relink-follows-the-live-predecessor
  (await (install-after-predecessor true)))

(t/deftest ^:async an-effective-relink-follows-only-the-missing-predecessor
  (await (install-after-predecessor false)))

(t/deftest ^:async buffered-fill-keeps-a-peer-stroke-and-sends-only-the-original-assignment
  (await
   (with-persistence
     (^:async fn [{:keys [store file-id requests requests$ response]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             group    (uuid/next)
             row      (system-row page-id shape-id 6)]
         (open-versioned-file store file-id (uuid/next) page-id shape-id)
         (ptk/emit! store (dwsh/update-shapes-buffer-start {:undo-group group})
                    (dwsh/update-shapes [shape-id] #(assoc-in % [:applied-tokens :fill] "Local")
                                        {:revision-undo-group group})
                    (dps/apply-remote-message (system-message file-id row) nil)
                    (dwsh/update-shapes-buffer-stop))
         (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer])) "fill buffered"))
         (t/is (= {:stroke-color "Blue" :fill "Local"}
                  (thp/shape-attr store file-id page-id shape-id :applied-tokens)))
         (let [local (first (get-in @store [:persistence :buffer]))]
           (ptk/emit! store ::dps/force-persist)
           (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests)
                                  "fill posted" {:signal requests$}))
           (let [body   (second (first (filter (comp #{:update-file-v2} first) @requests)))
                 commit (first (:commits body))
                 op     (get-in commit [:changes 0 :operations 0])]
             (t/is (not (contains? body :changes-version)))
             (t/is (= (:id local) (:commit-id commit)))
             (t/is (= group (:undo-group commit)))
             (t/is (= :patch-applied-tokens (:type op)))
             (t/is (= {:fill "Local"} (:set op)))
             (t/is (not (contains? op :val)))
             (rx/push! response (thp/save-response 6))
             (await (async/settle)))))))))

(t/deftest ^:async live-migration-preserves-a-rename-of-the-same-shape
  (await
   (with-persistence
     (^:async fn [{:keys [store file-id requests]}]
       (let [load-id   (uuid/next)
             page-id   (uuid/next)
             shape-id  (uuid/next)
             migration "0031-migrate-stroke-width-token-attr"
             previous  (disj fmg/available-migrations migration)
             data      (assoc-in (thp/file-data page-id shape-id "Original")
                                 [:pages-index page-id :objects shape-id :applied-tokens]
                                 {:stroke-width "Wide" :stroke-width-top "Custom"})
             before    (with-meta {:id file-id :vern 0 :revn 5
                                   :migrations previous :data data}
                         {::dps/fresh-file-read true})
             after     (-> before
                           (update :data fmg/migrate-data migration)
                           (update :migrations conj migration))
             row       (assoc (system-row page-id shape-id 6) :changes (replay/derive-resolved before after))
             message   (assoc (system-message file-id row) :load-id load-id)]
         (ptk/emit! store #(-> %
                               (assoc :workspace-load-id load-id :current-page-id page-id)
                               (assoc-in [:files file-id] before)
                               (dps/file-base-loaded before))
                    (checked-rename file-id page-id shape-id "Original" "Local")
                    (dps/apply-remote-message (assoc message :load-id (uuid/next)) nil))
         (await (async/settle))
         (t/is (= 5 (get-in @store [:files file-id :revn])))
         (ptk/emit! store (dps/apply-remote-message message nil))
         (await (async/settle))
         (t/is (= 6 (get-in @store [:files file-id :revn])))
         (t/is (= (vec (:migrations after)) (vec (get-in @store [:files file-id :migrations]))))
         (t/is (= "Local" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= {:stroke-width-left "Wide" :stroke-width-right "Wide"
                   :stroke-width-bottom "Wide" :stroke-width-top "Custom"}
                  (thp/shape-attr store file-id page-id shape-id :applied-tokens)))
         (t/is (empty? @requests)))))))

(t/deftest ^:async a-late-reconnect-result-matching-the-live-row-keeps-the-pending-fill
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id requests requests$ response]}]
          (let [load-id (uuid/next)
                page    (uuid/next)
                shape   (uuid/next)
                group   (uuid/next)
                row     (system-row page shape 6)
                change  {:type :mod-obj :id shape :page-id page}
                action  (pending-action file-id group
                                        (assoc change :operations [{:type :patch-applied-tokens :set {:fill "Local"}}])
                                        (assoc change :operations [{:type :patch-applied-tokens :remove [:fill]}]))]
            (open-versioned-file store file-id load-id page shape)
            (ptk/emit! store (dwu/append-undo (thp/undo-entry action) false)
                       action
                       (dps/request-catch-up file-id load-id {:reconnected true}))
            (await (async/wait-for #(seq @requests) "start the reconnect GET" {:signal requests$}))
            (ptk/emit! store (dps/apply-remote-message (system-message file-id row) nil))
            (await (async/settle))
            (t/is (= 6 (get-in @store [:files file-id :revn])))
            (rx/push! response {:head 6 :through 6 :vern 0 :rows [row]})
            (await (async/settle))
            (t/is (= [:get-file-changes] (mapv first @requests)))
            (t/is (= 1 (get-in @store [:persistence :remote-seq])))
            (t/is (nil? (get-in @store [:persistence :catch-up])))
            (ptk/emit! store dwu/undo)
            (await (async/settle))
            (t/is (= {:stroke-color "Blue"} (thp/shape-attr store file-id page shape :applied-tokens)))
            (ptk/emit! store dwu/redo)
            (await (async/settle))
            (t/is (= {:stroke-color "Blue" :fill "Local"}
                     (thp/shape-attr store file-id page shape :applied-tokens))))))))))

(t/deftest ^:async a-full-read-matching-an-unproved-pending-title-cannot-authorize-its-inverse
  (await
   (with-persistence
     (^:async fn [{:keys [store file-id requests requests$ response]}]
       (let [[page shape load-id] (repeatedly 3 uuid/next)
             sub    (record-local-history store)
             rename (fn [name] {:type :mod-page :id page :name name})]
         (try
           (open-versioned-file store file-id load-id page shape)
           (ptk/emit! store (dch/commit-changes {:redo-changes [(thp/rename page shape "Local")]
                                                 :undo-changes [(thp/rename page shape "Original")]})
                      (dch/commit-changes {:redo-changes [(rename "Same")] :undo-changes [(rename "Page")]})
                      (dps/reconcile-invalidated-file {:file-id file-id :revn 6 :vern 0} load-id))
           (await (async/wait-for #(some (comp #{:get-file} first) @requests)
                                  "read the peer title" {:signal requests$}))
           (t/is (= 2 (count (get-in @store [:workspace-undo :items]))))
           (rx/push! response {:id file-id :vern 0 :revn 6
                               :data (assoc-in (thp/file-data page shape "Original") [:pages-index page :name] "Same")})
           (await (async/settle))
           (t/is (= 2 (count (pcm/pending-commits (:persistence @store) file-id 0))))
           (ptk/emit! store dwu/undo)
           (await (async/settle))
           (t/is (= "Same" (get-in @store [:files file-id :data :pages-index page :name])))
           (t/is (= "Original" (thp/shape-name store file-id page shape)))
           (finally
             (rx/dispose! sub))))))))

(t/deftest ^:async a-fresh-base-keeps-an-independent-pending-assignment-in-history
  (await
   (with-persistence
     (^:async fn [{:keys [store file-id requests requests$ response]}]
       (let [page    (uuid/next)
             id      (uuid/next)
             load-id (uuid/next)
             group   (uuid/next)
             change  {:type :mod-obj :id id :page-id page}
             action  (pending-action file-id group
                                     (assoc change :operations [{:type :patch-applied-tokens :set {:fill "Local"}}])
                                     (assoc change :operations [{:type :patch-applied-tokens :remove [:fill]}]))]
         (open-versioned-file store file-id load-id page id)
         (ptk/emit! store (dwu/append-undo (thp/undo-entry action) false)
                    action
                    (dps/reconcile-invalidated-file {:file-id file-id :revn 6 :vern 0} load-id))
         (await (async/wait-for #(seq @requests) "read a fresh base" {:signal requests$}))
         (rx/push! response {:id file-id :vern 0 :revn 6
                             :data (thp/file-data page id "Original" :applied-tokens {:stroke-color "Blue"})})
         (await (async/settle))
         (t/is (= [:get-file] (mapv first @requests)))
         (t/is (= {:stroke-color "Blue" :fill "Local"} (thp/shape-attr store file-id page id :applied-tokens)))
         (ptk/emit! store dwu/undo)
         (await (async/settle))
         (t/is (= {:stroke-color "Blue"} (thp/shape-attr store file-id page id :applied-tokens))))))))

(t/deftest ^:async resolved-repair-gap-keeps-a-rename-created-during-the-read
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id requests requests$ response]}]
          (let [load-id  (uuid/next)
                page-id  (uuid/next)
                shape-id (uuid/next)
                six      (system-row page-id shape-id 6)
                seven    (-> (system-row page-id shape-id 7)
                             (assoc :repaired true)
                             (assoc-in [:changes 0 :tokens :set :stroke-color] "Green"))
                deliver  #(dps/apply-remote-message (system-message file-id %) nil)]
            (open-versioned-file store file-id load-id page-id shape-id)
            (ptk/emit! store (deliver seven))
            (await (async/wait-for #(seq @requests) "read the missing rows" {:signal requests$}))
            (t/is (= [:get-file-changes] (mapv first @requests)))
            (t/is (not (contains? (second (first @requests)) :changes-version)))
            (ptk/emit! store (checked-rename file-id page-id shape-id "Original" "Local")
                       (deliver six))
            (rx/push! response {:head 7 :through 7 :vern 0 :rows [six seven]})
            (await (async/settle))
            (ptk/emit! store (deliver six) (deliver seven))
            (await (async/settle))
            (t/is (= 2 (get-in @store [:persistence :remote-seq])))
            (t/is (= #{[7 (:id seven)]} (get-in @store [:persistence :file-order file-id :announced-repairs])))
            (t/is (= "Local" (thp/shape-name store file-id page-id shape-id)))
            (t/is (= {:stroke-color "Green"} (thp/shape-attr store file-id page-id shape-id :applied-tokens)))
            (t/is (= [:get-file-changes] (mapv first @requests))))))))))

(t/deftest an-uncertain-post-defers-resolved-deltas-until-its-outcome-is-known
  (let [id      (uuid/next)
        entry   (uuid/next)
        page    (uuid/next)
        shape   (uuid/next)
        file    (with-meta {:id id :revn 5 :vern 0
                            :data (thp/file-data page shape "Original")}
                  {::dps/fresh-file-read true})
        state   (dps/file-base-loaded
                 {:current-file-id id :workspace-load-id (uuid/next) :files {id file}
                  :persistence {:queue [entry]
                                :index {entry {:id entry :file-id id :file-vern 0
                                               ::dps/request-id (uuid/next) ::dps/uncertain true}}}}
                 file)
        apply'  (fn [state revn]
                  (let [msg (system-message id (system-row page shape revn))]
                    (ptk/update (dps/apply-remote-message msg nil) state)))
        updated (-> state (apply' 6) (apply' 8) (apply' 7))]
    (t/is (= file (get-in updated [:files id])))
    (t/is (= 8 (get-in updated [:persistence :rebase-recoveries id :minimum])))
    (t/is (nil? (get-in updated [:persistence :reconciliations id])))))

(t/deftest ^:async conflicting-stroke-intents-rebase-once-without-combining-the-strokes
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             change   (fn [side width]
                        {:type :mod-obj :page-id page-id :id shape-id
                         :operations [{:type :patch-applied-tokens :set {side (str "Width" width)}}
                                      {:type :set :attr :strokes :val [{:stroke-width width}]
                                       :ignore-touched true}]})
             mine     (change :stroke-width-top 4)
             peer     (change :stroke-width-left 6)
             group    (uuid/next)
             undo     (assoc mine :operations [{:type :set :attr :strokes :val [{:stroke-width 1}]
                                                :ignore-touched true}
                                               {:type :patch-applied-tokens :remove [:stroke-width-top]}])
             action   (pending-action file-id group mine undo)
             message  (file-message file-id (uuid/next) (revision-row file-id 6 (uuid/next) [peer]))]
         (open-versioned-file store file-id (uuid/next) page-id shape-id)
         (ptk/emit! store #(assoc-in % [:files file-id :data :pages-index page-id :objects shape-id :strokes]
                                     [{:stroke-width 1}])
                    (dwu/append-undo (thp/undo-entry action) false)
                    action
                    (dps/apply-remote-message message nil))
         (await (async/settle))
         (t/is (= 6 (get-in @store [:files file-id :revn])))
         (t/is (= {:stroke-width-top "Width4" :stroke-width-left "Width6"}
                  (thp/shape-attr store file-id page-id shape-id :applied-tokens)))
         (t/is (= [{:stroke-width 4}] (thp/shape-attr store file-id page-id shape-id :strokes)))
         (t/is (empty? (get-in @store [:workspace-undo :items])))
         (t/is (= -1 (get-in @store [:workspace-undo :index])))
         (t/is (= [undo] (:undo-changes (first (get-in @store [:persistence :buffer])))))
         (t/is (empty? @requests)))))))

(t/deftest ^:async a-proven-local-inverse-restores-the-new-predecessor
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests]}]
       (let [page    (uuid/next)
             id      (uuid/next)
             group   (uuid/next)
             redo    (thp/rename page id "Mine")
             undo    (thp/rename page id "Original")
             row     (assoc (system-row page id 6)
                            :changes [{:type :patch-entry :op :modify :page-id page :id id :set {:name "Peer"}}])
             action  (pending-action file-id group redo undo)]
         (open-versioned-file store file-id (uuid/next) page id)
         (ptk/emit! store (dwu/append-undo (thp/undo-entry action) false)
                    action
                    (dps/apply-remote-message (system-message file-id row) nil))
         (await (async/settle))
         (t/is (= "Mine" (thp/shape-name store file-id page id)))
         (t/is (= [undo] (:undo-changes (first (get-in @store [:persistence :buffer])))))
         (ptk/emit! store dwu/undo)
         (await (async/settle))
         (t/is (= "Peer" (thp/shape-name store file-id page id)))
         (ptk/emit! store dwu/redo)
         (await (async/settle))
         (t/is (= "Mine" (thp/shape-name store file-id page id)))
         (t/is (empty? @requests)))))))

(t/deftest ^:async recovered-library-effects-use-only-the-new-suffix
  (let [effects (atom [])]
    (await
     (mock/with-mocks*
       {dwl/library-change-effects (mock/stub (fn [id changes toast _]
                                                (swap! effects conj [id changes toast])
                                                (fn [state] state)))
        dwl/notify-sync-file (mock/stub (fn [] (fn [state] state)))}
       (await
        (with-persistence
          (^:async fn [{:keys [store file-id requests requests$ response]}]
            (let [load-id  (uuid/next)
                  page-id  (uuid/next)
                  shape-id (uuid/next)
                  six      (assoc (system-row page-id shape-id 6) :library-change true)
                  seven    (assoc (system-row page-id shape-id 7) :library-change true :repaired true
                                  :changes [{:type :patch-data :remove [:tokens-lib]}])]
              (open-versioned-file store file-id load-id page-id shape-id)
              (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
              (await (async/wait-for #(seq @requests) "reconnect read" {:signal requests$}))
              (ptk/emit! store (dwn/handle-file-change (system-message file-id six)))
              (rx/push! response {:head 7 :through 7 :vern 0 :rows [six seven]})
              (await (async/settle))
              (t/is (= [[file-id (:changes six) true] [file-id (:changes seven) false]] @effects))
              (t/is (= [:get-file-changes] (mapv first @requests)))))))))))

(t/deftest ^:async conflicting-announcement-and-catch-up-reconcile-without-applying-a-prefix
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id requests requests$ response]}]
          (let [page-id  (uuid/next)
                shape-id (uuid/next)
                six      (system-row page-id shape-id 6)
                seven    (system-row page-id shape-id 7)]
            (open-versioned-file store file-id (uuid/next) page-id shape-id)
            (ptk/emit! store (dps/apply-remote-message (system-message file-id seven) nil))
            (await (async/wait-for #(seq @requests) "read missing rows" {:signal requests$}))
            (rx/push! response {:head 7 :through 7 :vern 0 :rows [six (assoc seven :id (uuid/next))]})
            (await (async/wait-for #(= 2 (count @requests)) "read a fresh base" {:signal requests$}))
            (t/is (= 5 (get-in @store [:files file-id :revn])))
            (t/is (= 5 (get-in @store [:persistence :file-order file-id :through])))
            (t/is (= [:get-file-changes :get-file] (mapv first @requests))))))))))

(t/deftest ^:async independent-renames-only-index-the-remote-step
  (doseq [[source case] [[:websocket :independent] [:catch-up :independent] [:websocket :same-page]
                         [:websocket :component] [:websocket :unverified]]]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id store requests requests$ response]}]
         (let [load-id (uuid/next)
               page-id (uuid/next)
               peer-page (if (= case :same-page) page-id (uuid/next))
               shape-id (uuid/next)
               peer-id (uuid/next)
               current (cond-> (thp/file-data page-id shape-id "Original")
                         (= case :component)
                         (assoc-in [:pages-index page-id :objects shape-id :component-file] (uuid/next)))
               data (if (= case :same-page)
                      (thp/add-shape current page-id (get-in (thp/file-data page-id peer-id "Peer original")
                                                             [:pages-index page-id :objects peer-id]))
                      (-> current
                          (update :pages conj peer-page)
                          (update :pages-index merge (:pages-index (thp/file-data peer-page peer-id "Peer original")))))
               updated (atom [])
               local (if (= case :unverified)
                       (dch/commit {:file-id file-id :file-vern 0 :file-revn 5
                                    :redo-changes [(update (thp/rename page-id shape-id "Pending") :operations
                                                           conj {:type :set :attr :blocked
                                                                 :val (get-in current [:pages-index page-id :objects shape-id :blocked])})]
                                    :undo-changes [(thp/rename page-id shape-id "Original")]})
                       (checked-rename file-id page-id shape-id "Original" "Pending"))
               row (revision-row file-id 6 repair-session-id [(thp/rename peer-page peer-id "Peer changed")])]
           (await
            (mock/with-mocks*
              {cf/flags (if (= source :catch-up) #{:file-catch-up} #{})
               mw/ask! (mock/stub (fn [{:keys [cmd page-id]}]
                                    (when (= cmd :index/update)
                                      (swap! updated conj page-id))
                                    (rx/empty)))}
              (open-catch-up-file store file-id load-id page-id data)
              (ptk/emit! store local)
              (await (async/wait-for #(= [page-id] @updated) "the worker sees the local edit"))
              (reset! updated [])
              (if (= source :catch-up)
                (do (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
                    (await (async/wait-for #(seq @requests) "the incremental read starts" {:signal requests$}))
                    (rx/push! response {:vern 0 :head 6 :through 6 :rows [row]}))
                (ptk/emit! store (dps/apply-remote-message (file-message file-id repair-session-id row) nil)))
              (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn])) "the remote rename installs"))
              (await (async/settle))
              (t/is (= "Pending" (thp/shape-name store file-id page-id shape-id)))
              (t/is (= "Peer changed" (thp/shape-name store file-id peer-page peer-id)))
              (t/is (= (if (= case :independent) [peer-page] [page-id peer-page page-id]) @updated))
              (ptk/emit! store ::dps/force-persist)
              (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests) "the local rename is sent"
                                     {:signal requests$}))
              (rx/push! response (assoc (thp/rejection (:id @local)) :revn 6))
              (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue])) "the rejection settles"))
              (t/is (= "Original" (thp/shape-name store file-id page-id shape-id)))
              (t/is (= "Peer changed" (thp/shape-name store file-id peer-page peer-id)))))))))))

(t/deftest ^:async catch-up-keeps-a-verified-pending-rename
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response]}]
          (let [load-id (uuid/next)
                page-id (uuid/next)
                remote (uuid/next)
                local (uuid/next)
                data (thp/add-shape (thp/file-data page-id remote "Remote original") page-id
                                    (cts/setup-shape {:id local :type :rect :name "Local original"
                                                      :parent-id uuid/zero :frame-id uuid/zero}))]
            (open-catch-up-file store file-id load-id page-id data)
            (ptk/emit! store (checked-rename file-id page-id local "Local original" "Pending"))
            (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
            (await (async/wait-for #(seq @requests) "the read starts" {:signal requests$}))
            (rx/push! response {:vern 0 :head 6 :through 6
                                :rows [(revision-row file-id 6 repair-session-id
                                                     [(thp/rename page-id remote "Peer")])]})
            (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn])) "the remote rename installs"))
            (t/is (= "Peer" (thp/shape-name store file-id page-id remote)))
            (t/is (= "Pending" (thp/shape-name store file-id page-id local)))
            (t/is (= [:get-file-changes] (mapv first @requests))))))))))

(t/deftest ^:async catch-up-falls-back-when-a-pending-inverse-cannot-recover-the-base
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response]}]
          (let [load-id (uuid/next)
                page-id (uuid/next)
                shape-id (uuid/next)
                data (thp/file-data page-id shape-id "Original")
                remote [(thp/rename page-id shape-id "Peer")]]
            (open-catch-up-file store file-id load-id page-id data)
            (ptk/emit! store (checked-rename file-id page-id shape-id "Not the original" "Pending"))
            (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
            (await (async/wait-for #(seq @requests) "the incremental read starts" {:signal requests$}))
            (rx/push! response {:vern 0 :head 6 :through 6 :rows [(revision-row file-id 6 repair-session-id remote)]})
            (await (async/wait-for #(= 2 (count @requests)) "the read falls back" {:signal requests$}))
            (rx/push! response {:id file-id :vern 0 :revn 6 :data (thp/file-data page-id shape-id "Peer")})
            (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn])) "the server base installs"))
            (t/is (= "Pending" (thp/shape-name store file-id page-id shape-id)))
            (t/is (get-in @store [:persistence :buffer 0 :undo-uncertain]))
            (t/is (= [:get-file-changes :get-file] (mapv first @requests))))))))))

(t/deftest ^:async a-structural-patch-requires-a-full-read-with-a-pending-local-edit
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response]}]
          (let [load-id  (uuid/next)
                page-id  (uuid/next)
                shape-id (uuid/next)
                data     (thp/file-data page-id shape-id "Original")
                path     [:pages-index page-id :objects shape-id]
                value    (assoc (get-in data path) :name "Peer replacement" :opacity 0.5)
                changes  [{:type :patch-entry :op :replace :page-id page-id :id shape-id :value value}]
                row      {:id (uuid/next) :revn 6 :origin :system :changes changes}
                local    (checked-rename file-id page-id shape-id "Original" "Pending")]
            (open-catch-up-file store file-id load-id page-id data)
            (ptk/emit! store local)
            (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
            (await (async/wait-for #(seq @requests) "the incremental read starts" {:signal requests$}))
            (rx/push! response {:vern 0 :head 6 :through 6 :rows [row]})
            (await (async/wait-for #(= 2 (count @requests)) "the structural patch requires a full read"
                                   {:signal requests$}))
            (t/is (= 5 (get-in @store [:files file-id :revn])))
            (rx/push! response {:id file-id :vern 0 :revn 6 :data (assoc-in data path value)})
            (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn]))
                                         "the full read installs before replaying the pending edit"))
            (t/is (= "Pending" (thp/shape-name store file-id page-id shape-id)))
            (t/is (= 0.5 (thp/shape-attr store file-id page-id shape-id :opacity)))
            (t/is (= [(:id @local)] (mapv :id (get-in @store [:persistence :buffer]))))
            (t/is (= [:get-file-changes :get-file] (mapv first @requests))))))))))

(t/deftest ^:async catch-up-installs-a-complete-mixed-row
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response]}]
          (let [load-id  (uuid/next)
                page-id  (uuid/next)
                shape-id (uuid/next)
                data     (thp/file-data page-id shape-id "Original")
                changes  [{:type :patch-entry :op :modify :page-id page-id :id shape-id
                           :set {:opacity 0.5}}
                          {:type :mod-page :id page-id :name "Peer title"}]
                row-id   (uuid/next)]
            (open-catch-up-file store file-id load-id page-id data)
            (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
            (await (async/wait-for #(seq @requests) "the incremental read starts" {:signal requests$}))
            (rx/push! response {:vern 0 :head 6 :through 6
                                :rows [{:id row-id :revn 6 :origin :system :changes changes}]})
            (await (async/wait-for-store store #(= 6 (get-in @store [:files file-id :revn]))
                                         "the full mixed row installs"))
            (t/is (= row-id (get-in @store [:persistence :file-order file-id :seen 6])))
            (t/is (= "Peer title" (get-in @store [:files file-id :data :pages-index page-id :name])))
            (t/is (= 0.5 (thp/shape-attr store file-id page-id shape-id :opacity)))
            (t/is (nil? (:workspace-undo @store)))
            (t/is (= [:get-file-changes] (mapv first @requests))))))))))

(t/deftest ^:async catch-up-reports-a-missed-restore-only-after-installing-it
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [load-id (uuid/next)
             page-id (uuid/next)
             shape-id (uuid/next)]
         (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Before restore"))
         (ptk/emit! store (checked-rename file-id page-id shape-id "Before restore" "Pending"))
         (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true}))
         (await (async/wait-for #(seq @requests) "the incremental read starts" {:signal requests$}))
         (rx/push! response {:vern 1 :head 6 :status :unavailable :reason :base-mismatch})
         (await (async/wait-for #(= 2 (count @requests)) "a full read starts" {:signal requests$}))
         (rx/push! response {:id file-id :vern 1 :revn 6 :data (thp/file-data page-id shape-id "Restored")})
         (await (async/wait-for-store store #(= :file-restored (get-in @store [::modal/modal :type])) "the restore is announced"))
         (let [notice (::modal/modal @store)]
           (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= {:unsaved true} (:props notice)))
           (ptk/emit! store #(dps/file-base-loaded % (vary-meta (get-in % [:files file-id])
                                                                assoc ::dps/fresh-file-read true))
                      (dps/request-catch-up file-id load-id {:reconnected true}))
           (await (async/wait-for #(= 3 (count @requests)) "the restored file starts another read" {:signal requests$}))
           (ptk/emit! store (dps/reconcile-restored-file {:file-id file-id :vern 1 :label "Version"}))
           (rx/push! response {:vern 1 :head 7 :through 7
                               :rows [(revision-row file-id 7 repair-session-id
                                                    [(thp/rename page-id shape-id "After restore")])]})
           (await (async/wait-for-store store #(= 7 (get-in @store [:files file-id :revn])) "the duplicate did not cancel recovery"))
           (await (async/settle))
           (t/is (= notice (::modal/modal @store)))
           (t/is (= [:get-file-changes :get-file :get-file-changes] (mapv first @requests)))))))))

(t/deftest ^:async a-restore-recovers-newer-changes-and-unblocks-other-files
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response]}]
          (let [load-id (uuid/next)
                page-id (uuid/next)
                shape-id (uuid/next)
                other-file-id (uuid/next)
                old-file (checked-rename file-id page-id shape-id "Before restore" "Pending")
                other-file (local-commit other-file-id)]
            (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Before restore"))
            (ptk/emit! store (dps/reconcile-restored-file {:file-id file-id :vern 1 :label "Version"}))
            (await (async/wait-for #(seq @requests) "the restore GET starts" {:signal requests$}))
            (ptk/emit! store old-file other-file ::dps/force-persist)
            (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :queue])))
                                         "both files have edits waiting to save"))
            (ptk/emit! store
                       (dps/apply-remote-message
                        (assoc (file-message file-id repair-session-id
                                             (revision-row file-id 7 repair-session-id
                                                           [(thp/rename page-id shape-id "After restore")]))
                               :vern 1)
                        nil))
            (rx/push! response {:id file-id :vern 1 :revn 6 :data (thp/file-data page-id shape-id "Restored")})
            (await (async/wait-for #(= 2 (count @requests)) "the older GET is retried" {:signal requests$}))
            (t/is (= 0 (get-in @store [:files file-id :vern])))
            (rx/push! response {:id file-id :vern 1 :revn 7 :data (thp/file-data page-id shape-id "After restore")})
            (await (async/wait-for #(= 3 (count @requests)) "the unrelated edit can be sent" {:signal requests$}))
            (t/is (= [:get-file :get-file :update-file-v2] (mapv first @requests)))
            (t/is (= other-file-id (get-in @requests [2 1 :id])))
            (t/is (= "After restore" (thp/shape-name store file-id page-id shape-id)))
            (t/is (true? (get-in @store [::modal/modal :props :unsaved]))))))))))

(t/deftest ^:async an-out-of-order-restore-preserves-the-newer-undo-history
  (await
   (mock/with-mocks*
     {cf/flags #{}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response]}]
          (let [load-id (uuid/next)
                page-id (uuid/next)
                shape-id (uuid/next)
                notify (fn [revn vern label]
                         (dwn/handle-file-restored {:type :file-restored :file-id file-id
                                                    :revn revn :vern vern :label label}))
                new-history {:items [{:undo-changes [(thp/rename page-id shape-id "New version")]}]
                             :index 0}]
            (open-catch-up-file store file-id load-id page-id
                                (thp/file-data page-id shape-id "Original"))
            (ptk/emit! store (notify 7 2 "Second"))
            (await (async/wait-for #(= :get-file (ffirst @requests))
                                   "the current restore requests a full read" {:signal requests$}))
            (t/is (nil? (::modal/modal @store)))
            (rx/push! response {:id file-id :vern 2 :revn 7
                                :data (thp/file-data page-id shape-id "New version")})
            (await (async/wait-for-store store #(= :file-restored (get-in @store [::modal/modal :type]))
                                         "the second restore installs and is announced"))
            (t/is (= "Second" (get-in @store [::modal/modal :props :label])))
            (ptk/emit! store #(assoc % :workspace-undo new-history)
                       (modal/hide)
                       (notify 6 1 "First"))
            (await (async/settle))
            (t/is (= [:get-file] (mapv first @requests)))
            (t/is (= load-id (:workspace-load-id @store)))
            (t/is (= new-history (:workspace-undo @store)))
            (t/is (= "New version" (thp/shape-name store file-id page-id shape-id)))
            (t/is (nil? (::modal/modal @store))))))))))

(t/deftest ^:async an-unordered-legacy-restore-only-probes-the-installed-version
  (await
   (mock/with-mocks*
     {cf/flags #{}}
     (await
      (with-persistence
        (^:async fn [{:keys [file-id store requests requests$ response]}]
          (let [load-id (uuid/next)
                page-id (uuid/next)
                shape-id (uuid/next)
                data (thp/file-data page-id shape-id "Current version")
                undo {:index 0 :items [{:undo-changes [(thp/rename page-id shape-id "Earlier name")]}]}]
            (open-catch-up-file store file-id load-id page-id data)
            (ptk/emit! store #(assoc % :workspace-undo undo)
                       (dwn/handle-file-restored {:type :file-restored :file-id file-id :vern 1}))
            (await (async/wait-for #(= :get-file (ffirst @requests))
                                   "the legacy notice requests a proof read" {:signal requests$}))
            (rx/push! response {:id file-id :vern 0 :revn 5 :data data})
            (await (async/wait-for-store store #(empty? (get-in @store [:persistence :reconciliations]))
                                         "the read proves the base did not change"))
            (t/is (= [:get-file] (mapv first @requests)))
            (t/is (= load-id (:workspace-load-id @store)))
            (t/is (= undo (:workspace-undo @store)))
            (t/is (nil? (::modal/modal @store))))))))))

(defn- ^:async check-catch-up-settles-save-in-order
  [same-page]
  (let [timer (rx/subject)
        sent 40
        until 43
        saved 44
        head 45]
    (await
     (mock/with-mocks*
       {cf/flags #{:file-catch-up}
        rx/timer (mock/stub (fn [ms]
                              (if (= ms @#'dps/unseen-changes-timeout-ms) timer (rx/subject))))}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$ response]}]
            (let [load-id (uuid/next)
                  page-id (uuid/next)
                  peer-page (if same-page page-id (uuid/next))
                  peer-id (uuid/next)
                  local-id (uuid/next)
                  local-data (thp/file-data page-id local-id "Local original")
                  peer-data (thp/file-data peer-page peer-id "Peer original")
                  data (if same-page
                         (thp/add-shape local-data page-id (get-in peer-data [:pages-index page-id :objects peer-id]))
                         (-> local-data
                             (update :pages conj peer-page)
                             (update :pages-index merge (:pages-index peer-data))))
                  commit (checked-rename file-id page-id local-id "Local original" "Saved edit")
                  prior (mapv (fn [revn]
                                (revision-row file-id revn repair-session-id
                                              [(thp/rename peer-page peer-id (str "Peer " revn))]))
                              [41 42 43])
                  answer (assoc (thp/save-response until) :recovery (thp/recovery :catch-up sent prior))
                  own (peek (:written answer))
                  applied (atom nil)
                  later (revision-row file-id head repair-session-id [(thp/rename peer-page peer-id "Later")])]
              (open-catch-up-file store file-id load-id page-id data sent)
              (ptk/emit! store commit ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @requests)) "the local rename is sent" {:signal requests$}))
              (t/is (= sent (get-in @requests [0 1 :revn])))
              (ptk/emit! store (checked-rename file-id page-id local-id "Saved edit" "Still pending")
                         (dps/request-catch-up file-id load-id {:minimum head}))
              (rx/push! response answer)
              (await (async/wait-for-store store #(get-in @store [:persistence :index (:id @commit) ::dps/save-result])
                                           "the save is waiting for its predecessor"))
              (rx/push! timer :tick)
              (await (async/wait-for #(= 2 (count @requests)) "the predecessor read starts" {:signal requests$}))
              (t/is (= [:get-file-changes {:file-id file-id :vern 0 :since sent :until until
                                           :expected-next-revision-id (:id own)}]
                       (second @requests)))
              (->> (ptk/input-stream store)
                   (rx/filter (ptk/type? ::dch/rebase-commits))
                   (rx/map (comp :changes deref))
                   (rx/filter seq)
                   (rx/take 1)
                   (rx/subs! #(reset! applied %)))
              (rx/push! response {:vern 0 :head head :through until :rows prior})
              (await (async/wait-for #(= 3 (count @requests)) "the later demand is read separately" {:signal requests$}))
              (t/is (= [:get-file-changes {:file-id file-id :vern 0 :since saved}] (last @requests)))
              (t/is (= (if same-page
                         ["Saved edit" "Local original" "Peer 41" "Peer 42" "Peer 43" "Saved edit" "Still pending"]
                         ["Peer 41" "Peer 42" "Peer 43"])
                       (into [] (comp (mapcat :operations) (filter #(= :name (:attr %))) (map :val)) @applied)))
              (t/is (= "Peer 43" (thp/shape-name store file-id peer-page peer-id)))
              (t/is (= "Still pending" (thp/shape-name store file-id page-id local-id)))
              (rx/push! response {:vern 0 :head head :through head :rows [later]})
              (await (async/wait-for-store store #(= head (get-in @store [:files file-id :revn])) "the last revision installs"))
              (t/is (= "Later" (thp/shape-name store file-id peer-page peer-id)))
              (t/is (= "Still pending" (thp/shape-name store file-id page-id local-id)))
              (t/is (= 4 (get-in @store [:persistence :remote-seq]))
                    "only peer rows count as remote deltas")
              (t/is (= 1 (count (filter #(= :update-file-v2 (first %)) @requests))))))))))))

(t/deftest ^:async catch-up-rebases-the-save-and-the-pending-edit-over-the-same-page
  (await (check-catch-up-settles-save-in-order true)))

(t/deftest ^:async catch-up-installs-predecessors-on-an-independent-page-before-settling
  (await (check-catch-up-settles-save-in-order false)))

(defn- ^:async check-save-catch-up-demand
  [{:keys [winner reconnect-before demand-after follow-up] head :head :or {head 44}}]
  (let [timer (rx/subject)
        save-rpc (rx/subject)
        bounded-rpc (rx/subject)
        next-rpc (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{:file-catch-up}
        rx/timer (mock/stub (fn [ms]
                              (if (= ms @#'dps/unseen-changes-timeout-ms) timer (rx/subject))))}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$]}]
            (let [load-id   (uuid/next)
                  page-id   (uuid/next)
                  peer-page (uuid/next)
                  local-id  (uuid/next)
                  peer-id   (uuid/next)
                  peer      (uuid/next)
                  peer-data (thp/file-data peer-page peer-id "Peer original")
                  data      (-> (thp/file-data page-id local-id "Local original")
                                (update :pages conj peer-page)
                                (update :pages-index merge (:pages-index peer-data)))
                  edit      (checked-rename file-id page-id local-id "Local original" "Saved")
                  pending   (checked-rename file-id page-id local-id "Saved" "Pending")
                  row       (fn [revn] (revision-row file-id revn peer
                                                     [(thp/rename peer-page peer-id (str "Peer " revn))]))
                  prior     (mapv row [41 42 43])
                  answer    (assoc (thp/save-response 43) :recovery (thp/recovery :catch-up 40 prior))
                  own       (select-keys (peek (:written answer)) [:revn :id])
                  bounded   {:vern 0 :head head :through 43 :rows prior}]
              (open-catch-up-file store file-id load-id page-id data 40)
              (ptk/emit! store edit ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @requests)) "the local save is sent" {:signal requests$}))
              (ptk/emit! store pending)
              (when reconnect-before
                (ptk/emit! store (dps/request-catch-up file-id load-id {:reconnected true})))
              (rx/push! save-rpc answer)
              (await (async/wait-for-store store #(get-in @store [:persistence :index (:id @edit) ::dps/save-result])
                                           "the save is waiting for its predecessors"))
              (rx/push! timer :tick)
              (await (async/wait-for #(= 2 (count @requests)) "the bounded read starts" {:signal requests$}))
              (t/is (= [:get-file-changes {:file-id file-id :vern 0 :since 40 :until 43
                                           :expected-next-revision-id (:id own)}]
                       (second @requests)))
              (when demand-after
                (ptk/emit! store (dps/request-catch-up file-id load-id demand-after)))

              (if (= winner :websocket)
                (doseq [delta prior]
                  (ptk/emit! store (dps/apply-remote-message (file-message file-id peer delta) nil))
                  (await (async/wait-for-store store #(>= (get-in @store [:files file-id :revn]) (:revn delta))
                                               "the exact WebSocket revision is installed")))
                (rx/push! bounded-rpc bounded))
              (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                           "the confirmed save leaves the queue"))
              (await (async/settle))
              (when (= winner :websocket)
                (rx/push! bounded-rpc bounded)
                (await (async/settle)))
              (t/is (= 44 (get-in @store [:files file-id :revn])))
              (t/is (= "Peer 43" (thp/shape-name store file-id peer-page peer-id)))
              (t/is (= "Pending" (thp/shape-name store file-id page-id local-id)))
              (t/is (= 3 (get-in @store [:persistence :remote-seq]))
                    "the predecessors are installed only once")

              (if follow-up
                (let [[cmd revn] follow-up
                      peer-name (str "Peer " (if (= revn 44) 43 revn))]
                  (await (async/wait-for #(= 3 (count @requests)) "the remaining demand starts a follow-up"
                                         {:signal requests$}))
                  (t/is (= [:update-file-v2 :get-file-changes cmd] (mapv first @requests)))
                  (case cmd
                    :get-file
                    (do
                      (t/is (= "no-store" (-> @requests peek second meta ::rp/cache)))
                      (rx/push! next-rpc {:id file-id :vern 0 :revn revn
                                          :data (-> data
                                                    (assoc-in [:pages-index page-id :objects local-id :name] "Saved")
                                                    (assoc-in [:pages-index peer-page :objects peer-id :name] peer-name))}))
                    :get-file-changes
                    (do
                      (t/is (= {:file-id file-id :vern 0 :since 44} (-> @requests peek second)))
                      (rx/push! next-rpc {:vern 0 :head revn :through revn
                                          :rows (if (= revn 44) [] [(row revn)])})))
                  (await (async/wait-for-store store #(and (nil? (get-in @store [:persistence :catch-up]))
                                                           (nil? (get-in @store [:persistence :reconciliations file-id])))
                                               "the follow-up satisfies the remaining demand"))
                  (t/is (= revn (get-in @store [:files file-id :revn])))
                  (t/is (= peer-name (thp/shape-name store file-id peer-page peer-id)))
                  (t/is (= "Pending" (thp/shape-name store file-id page-id local-id)))
                  (t/is (= 3 (count @requests))))
                (do
                  (t/is (= [:update-file-v2 :get-file-changes] (mapv first @requests)))
                  (t/is (nil? (get-in @store [:persistence :catch-up])))
                  (t/is (not (:undo-uncertain (first (get-in @store [:persistence :buffer])))))))))
          (fn [cmd params]
            (->> (case cmd
                   :update-file-v2 save-rpc
                   :get-file-changes (if (:until params) bounded-rpc next-rpc)
                   :get-file next-rpc
                   (rx/empty))
                 (rx/take 1)
                 (rx/observe-on :async)))))))))

(t/deftest ^:async exact-websocket-proof-retires-the-saves-incremental-read
  (await (check-save-catch-up-demand {:winner :websocket})))

(t/deftest ^:async exact-websocket-proof-keeps-a-later-revision-demand
  (await (check-save-catch-up-demand {:winner :websocket :demand-after {:minimum 45}
                                      :follow-up [:get-file 45]})))

(t/deftest ^:async exact-websocket-proof-keeps-a-reconnect-the-bounded-read-took
  (await (check-save-catch-up-demand {:winner :websocket :reconnect-before true
                                      :follow-up [:get-file 44]})))

(t/deftest ^:async exact-websocket-proof-keeps-a-reconnect-during-the-bounded-read
  (await (check-save-catch-up-demand {:winner :websocket :demand-after {:reconnected true}
                                      :follow-up [:get-file 44]})))

(t/deftest ^:async exact-websocket-proof-keeps-a-forced-full-read
  (await (check-save-catch-up-demand {:winner :websocket :demand-after {:force-reload true}
                                      :follow-up [:get-file 44]})))

(t/deftest ^:async a-completed-bounded-read-covers-the-reconnect-it-took
  (await (check-save-catch-up-demand {:winner :get :reconnect-before true})))

(t/deftest ^:async a-completed-bounded-read-keeps-a-later-reconnect
  (await (check-save-catch-up-demand {:winner :get :demand-after {:reconnected true}
                                      :follow-up [:get-file-changes 44]})))

(t/deftest ^:async a-completed-bounded-read-recovers-a-newer-head-separately
  (await (check-save-catch-up-demand {:winner :get :head 45
                                      :follow-up [:get-file-changes 45]})))

(defn- ^:async check-save-catch-up-falls-back
  [fault]
  (let [timer (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{:file-catch-up}
        rx/timer (mock/stub (fn [ms]
                              (if (= ms @#'dps/unseen-changes-timeout-ms) timer (rx/subject))))}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$ response]}]
            (let [page-id (uuid/next)
                  shape-id (uuid/next)
                  peer-id (uuid/next)
                  load-id (uuid/next)
                  data (thp/add-shape (thp/file-data page-id shape-id "Original") page-id
                                      (cts/setup-shape {:id peer-id :type :rect :name "Peer original"
                                                        :parent-id uuid/zero :frame-id uuid/zero}))
                  edit (checked-rename file-id page-id shape-id
                                       (if (= fault :unsafe-inverse) "Wrong old name" "Original")
                                       "Local")
                  row (revision-row file-id 6 repair-session-id [(thp/rename page-id peer-id "Incremental")])
                  answer (assoc (thp/save-response 6) :recovery (thp/recovery :catch-up 5 [row]))
                  incremental {:vern 0 :head 7 :through 6 :rows [row]}]
              (open-catch-up-file store file-id load-id page-id data)
              (ptk/emit! store edit ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
              (rx/push! response answer)
              (await (async/wait-for-store store #(get-in @store [:persistence :index (:id @edit) ::dps/save-result])
                                           "the save is waiting for the peer"))
              (rx/push! timer :tick)
              (await (async/wait-for #(= 2 (count @requests)) "the incremental read starts" {:signal requests$}))
              (rx/push! response (case fault
                                   :base-mismatch {:vern 0 :head 7 :status :unavailable :reason :base-mismatch}
                                   :invalid-get (assoc incremental :rows [])
                                   :unsafe-inverse incremental))
              (await (async/wait-for #(= 3 (count @requests)) "the full read replaces the unsafe replay"
                                     {:signal requests$}))
              (t/is (= "Peer original" (thp/shape-name store file-id page-id peer-id)))
              (rx/push! response {:id file-id :vern 0 :revn 7
                                  :data (assoc-in data [:pages-index page-id :objects shape-id :name] "Stored")})
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "the fresh file settles the save"))
              (t/is (= "Stored" (thp/shape-name store file-id page-id shape-id)))
              (t/is (= [:update-file-v2 :get-file-changes :get-file] (mapv first @requests)))))))))))

(t/deftest ^:async catch-up-with-a-rejected-next-row-precondition-reads-the-file-once
  (await (check-save-catch-up-falls-back :base-mismatch)))

(t/deftest ^:async catch-up-cannot-settle-a-save-from-an-incomplete-get
  (await (check-save-catch-up-falls-back :invalid-get)))

(t/deftest ^:async catch-up-cannot-settle-a-save-with-an-unsafe-local-inverse
  (await (check-save-catch-up-falls-back :unsafe-inverse)))

(defn- open-linked-library
  [store file-id library]
  (ptk/emit! store #(-> %
                        (assoc-in [:files (:id library)] (assoc library :library-of file-id))
                        (dps/file-base-loaded library))))

(t/deftest ^:async two-library-links-and-the-open-file-recover-independently
  (let [library-a (uuid/next)
        library-b (uuid/next)
        reads     {library-a (rx/subject) library-b (rx/subject)}
        open-read (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{:file-catch-up}}
       (await
        (with-persistence
          (^:async fn [{:keys [store file-id requests requests$]}]
            (let [[page shape load-id] (repeatedly 3 uuid/next)
                  data (thp/file-data page shape "Original")
                  lib  (fn [id]
                         (with-meta {:id id :vern 0 :revn 5 :data data
                                     :library-link-id [load-id (uuid/next)]}
                           {::dps/fresh-file-read true ::dps/direct-file-read true}))
                  request #(dps/request-catch-up % load-id {:minimum 6 :notice-vern 0 :library-notice true})
                  reply   (fn [id name]
                            {:head 6 :through 6 :vern 0 :head-modified-at (ct/inst 2000)
                             :rows [(revision-row id 6 repair-session-id [(thp/rename page shape name)])]})]
              (open-catch-up-file store file-id load-id page data)
              (open-linked-library store file-id (lib library-a))
              (open-linked-library store file-id (lib library-b))
              (ptk/emit! store (request library-a) (request library-a) (request library-b)
                         (dps/request-catch-up file-id load-id {:minimum 6}))
              (await (async/wait-for #(= 3 (count @requests)) "three targets start independent reads"
                                     {:signal requests$}))
              (t/is (= #{library-a library-b file-id} (into #{} (map (comp :file-id second)) @requests)))
              (rx/push! (get reads library-a) (reply library-a "Library A"))
              (await (async/wait-for-store store #(= 6 (get-in @store [:files library-a :revn])) "only A installs"))
              (t/is (get-in @store [:persistence :library-catch-up library-b :token]))
              (t/is (get-in @store [:persistence :catch-up :token]))
              (rx/push! (get reads library-b) (reply library-b "Library B"))
              (rx/push! open-read (reply file-id "Open file"))
              (await (async/wait-for-store store #(and (= 6 (get-in @store [:files library-b :revn]))
                                                       (= 6 (get-in @store [:files file-id :revn])))
                                           "B and the open file also install"))
              (t/is (= ["Library A" "Library B" "Open file"]
                       (mapv #(thp/shape-name store % page shape) [library-a library-b file-id])))
              (t/is (= [:get-file-changes :get-file-changes :get-file-changes] (mapv first @requests)))))
          (fn [cmd params]
            (if (= cmd :get-file-changes)
              (rx/observe-on :async (get reads (:file-id params) open-read))
              (rx/empty)))))))))

(t/deftest ^:async a-linked-library-save-reads-its-structural-predecessor-without-reloading
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id requests requests$ response answers]}]
          (let [[library-id page-id shape-id new-page new-shape load-id] (repeatedly 6 uuid/next)
                data     (thp/file-data page-id shape-id "Original")
                date     (ct/inst 2000)
                library  (with-meta {:id library-id :vern 0 :revn 5 :data data
                                     :library-link-id [load-id (uuid/next)] :modified-at (ct/inst 1000)}
                           {::dps/fresh-file-read true ::dps/direct-file-read true})
                edit     (checked-rename library-id page-id shape-id "Original" "Mine")
                pending  (checked-rename library-id page-id shape-id "Mine" "Pending")
                created  (get-in (thp/file-data new-page new-shape "New shape") [:pages-index new-page])
                prior    {:id (uuid/next) :revn 6 :origin :system
                          :changes [{:type :patch-entry :section :pages-index :id new-page :op :create :value created}
                                    {:type :patch-data :set {:pages [page-id new-page]}}]}
                answer   (assoc (thp/save-response 6) :recovery (thp/recovery :catch-up 5 [prior]))
                own-id   (:id (peek (:written answer)))]
            (ptk/emit! store #(assoc % :workspace-load-id load-id))
            (open-linked-library store file-id library)
            (ptk/emit! store edit ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @requests)) "the library save is sent" {:signal requests$}))
            (ptk/emit! store pending)
            (await (thp/answer! response answers answer))
            (await (async/wait-for #(= 2 (count @requests)) "the confirmed save requests its predecessors"
                                   {:signal requests$}))
            (t/is (= [:get-file-changes {:file-id library-id :vern 0 :since 5 :until 6
                                         :expected-next-revision-id own-id}]
                     (second @requests)))
            (rx/push! response {:head 7 :through 6 :vern 0 :head-modified-at date :rows [prior]})
            (await (async/wait-for-store store #(= 7 (get-in @store [:files library-id :revn]))
                                         "the predecessor and own edit install"))
            (t/is (= "Pending" (thp/shape-name store library-id page-id shape-id)))
            (t/is (= "New shape" (thp/shape-name store library-id new-page new-shape)))
            (t/is (= date (get-in @store [:files library-id :modified-at])))
            (t/is (= [:update-file-v2 :get-file-changes] (mapv first @requests))))))))))

(t/deftest ^:async a-linked-library-ack-without-an-edit-reads-predecessors-and-then-a-newer-head
  (await
   (mock/with-mocks*
     {cf/flags #{:file-catch-up}}
     (await
      (with-persistence
        (^:async fn [{:keys [store file-id requests requests$ response answers]}]
          (let [[library-id page-id shape-id new-page new-shape load-id] (repeatedly 6 uuid/next)
                data     (thp/file-data page-id shape-id "Original")
                before   (ct/inst 1000)
                date     (ct/inst 3000)
                library  (with-meta {:id library-id :vern 0 :revn 5 :data data
                                     :library-link-id [load-id (uuid/next)] :modified-at before}
                           {::dps/fresh-file-read true ::dps/direct-file-read true})
                edit     (checked-rename library-id page-id shape-id "Original" "Optimistic")
                created  (get-in (thp/file-data new-page new-shape "New shape") [:pages-index new-page])
                prior    {:id (uuid/next) :revn 6 :origin :system
                          :changes [{:type :patch-entry :section :pages-index :id new-page :op :create :value created}
                                    {:type :patch-data :set {:pages [page-id new-page]}}]}
                later    (revision-row library-id 7 repair-session-id [(thp/rename new-page new-shape "Later")])
                answer   {:revn 6 :vern 0 :written [] :accepted-no-effect true
                          :recovery (thp/recovery :catch-up 5 [prior])}]
            (ptk/emit! store #(assoc % :workspace-load-id load-id))
            (open-linked-library store file-id library)
            (ptk/emit! store edit ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @requests)) "the POST is in flight" {:signal requests$}))
            (ptk/emit! store (dps/request-catch-up library-id load-id
                                                   {:minimum 7 :notice-vern 0 :library-notice true}))
            (await (async/settle))
            (t/is (= [:update-file-v2] (mapv first @requests)))
            (await (thp/answer! response answers answer))
            (await (async/wait-for #(= 2 (count @requests)) "the acknowledged prefix needs its predecessor"
                                   {:signal requests$}))
            (t/is (= [:get-file-changes {:file-id library-id :vern 0 :since 5 :until 6}]
                     (second @requests)))
            (rx/push! response {:head 7 :through 6 :vern 0 :head-modified-at date :rows [prior]})
            (await (async/wait-for #(= 3 (count @requests)) "read the rest after settling the POST"
                                   {:signal requests$}))
            (t/is (empty? (get-in @store [:persistence :queue])))
            (t/is (= "Original" (thp/shape-name store library-id page-id shape-id)))
            (t/is (= before (get-in @store [:files library-id :modified-at])))
            (t/is (= [:get-file-changes {:file-id library-id :vern 0 :since 6}] (peek @requests)))
            (rx/push! response {:head 7 :through 7 :vern 0 :head-modified-at date :rows [later]})
            (await (async/wait-for-store store #(= 7 (get-in @store [:files library-id :revn]))
                                         "install the remaining revision"))
            (t/is (= "Later" (thp/shape-name store library-id new-page new-shape)))
            (t/is (= date (get-in @store [:files library-id :modified-at]))))))))))

(defn- library-reload-answer
  [library-id page-id]
  (let [peer (uuid/next)
        rows (mapv #(revision-row library-id % peer [{:type :mod-page :id page-id :name "Peer"}])
                   [41 42 43])]
    (assoc (thp/save-response 43) :recovery (thp/recovery :reload 40 rows))))

(defn- get-save-and-read-requests
  [requests]
  (filterv (comp #{:update-file-v2 :get-file :get-file-changes} first) @requests))

(t/deftest a-file-with-library-effects-is-complete-but-a-team-delivery-never-is
  (let [base     (assoc (order/loaded 0 5) :incremental-base true)
        complete {:type :file-change :library-change true :revn 6 :revision-ids [(uuid/next)]}
        legacy   (order/applied base {:type :library-change :revn 6})
        partial  (order/applied base (assoc complete :type :library-change))
        later    (order/applied partial {:type :file-change :revn 7 :revision-ids [(uuid/next)]})]
    (t/is (order/proven-base? (order/applied base complete) 6))
    (t/is (:filtered legacy))
    (t/is (not (order/proven-base? legacy 6)))
    (t/is (not (order/proven-base? later 7)))
    (t/is (= 5 (:through later)))))

(defn- ^:async check-filtered-library-save
  [in-flight?]
  (await
   (with-persistence
     (^:async fn [{:keys [store file-id requests requests$ response]}]
       (let [[library page shape revision] (repeatedly 4 uuid/next)
             base    (with-meta {:id library :vern 0 :revn 5
                                 :data (thp/file-data page shape "Original")}
                       {::dps/fresh-file-read true})
             message {:type :library-change :file-id library :modified-at (ct/now)
                      :session-id (uuid/next) :profile-id (uuid/next) :vern 0 :revn 6
                      :revision-ids [revision]
                      :changes [{:type :mod-obj :id shape :page-id page
                                 :operations [{:type :set :attr :opacity :val 0.5}]}]}
             order   #(get-in @store [:persistence :file-order library])
             send    (^:async fn []
                       (ptk/emit! store (checked-rename library page shape "Original" "Mine") ::dps/force-persist)
                       (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests)
                                              "send the library save" {:signal requests$})))]
         (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
         (open-linked-library store file-id base)
         (when in-flight? (await (send)))
         (ptk/emit! store (dwn/handle-library-change message) (dwn/handle-library-change message))
         (await (async/settle))
         (t/is (= 0.5 (thp/shape-attr store library page shape :opacity)))
         (t/is (= {:latest 6 :through 5 :filtered true :seen {6 revision}}
                  (select-keys (order) [:latest :through :filtered :seen])))
         (t/is (not (:incremental-base (order))))
         (when-not in-flight? (await (send)))
         (t/is (= [:update-file-v2] (mapv first (get-save-and-read-requests requests))))
         (rx/push! response (cond-> (thp/save-response 6)
                              in-flight? (assoc :recovery (thp/recovery :wait 5 [{:revn 6 :id revision}]))))
         (await (async/settle))
         (let [calls (get-save-and-read-requests requests)]
           (t/is (= [:update-file-v2 :get-file] (mapv first calls)))
           (t/is (= "no-store" (::rp/cache (meta (second (last calls)))))))
         (rx/push! response (assoc base :revn 7 :data (assoc-in (thp/file-data page shape "Mine" :opacity 0.5)
                                                                [:pages-index page :name] "Omitted")))
         (await (async/settle))
         (t/is (= "Omitted" (get-in @store [:files library :data :pages-index page :name])))
         (t/is (= file-id (get-in @store [:files library :library-of])))
         (t/is (= 7 (:through (order))))
         (t/is (not (:filtered (order))))
         (t/is (empty? (get-in @store [:persistence :queue]))))))))

(t/deftest ^:async a-filtered-library-row-cannot-prove-the-next-save-base
  (await (check-filtered-library-save false)))

(t/deftest ^:async a-filtered-library-row-cannot-prove-an-in-flight-save-predecessor
  (await (check-filtered-library-save true)))

(defn- ^:async answer-reconciliation
  [store read result]
  (let [applied (async/observe
                 (->> (ptk/input-stream store)
                      (rx/filter (ptk/type? ::dps/reconciliation-result))
                      (rx/take 1)))]
    (if (instance? js/Error result)
      (rx/error! read result)
      (rx/push! read result))
    (await applied)))

(t/deftest ^:async a-restored-linked-library-settles-its-save-and-keeps-the-consumer-open
  (let [save (rx/subject)
        read (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{}}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$]}]
            (let [library-id (uuid/next)
                  lib-page   (uuid/next)
                  lib-shape  (uuid/next)
                  load-id    (uuid/next)
                  page-id    (uuid/next)
                  shape-id   (uuid/next)
                  synced-at  (ct/now)
                  link       {:library-of file-id :synced-at synced-at :is-indirect true}
                  library    (merge link {:id library-id :vern 0 :revn 40
                                          :data (thp/file-data lib-page lib-shape "Original library")})
                  restored   {:id library-id :vern 93 :revn 45
                              :data (thp/file-data lib-page lib-shape "Restored library")}]
              (open-catch-up-file store file-id load-id page-id (thp/file-data page-id shape-id "Consumer"))
              (open-linked-library store file-id library)
              (ptk/emit! store #(assoc-in % [:workspace-local :selected] #{shape-id})
                         (checked-rename library-id lib-page lib-shape "Original library" "Confirmed")
                         ::dps/force-persist)
              (await (async/wait-for #(= 1 (count (get-save-and-read-requests requests)))
                                     "the first library edit is sent" {:signal requests$}))
              (rx/push! save (library-reload-answer library-id lib-page))
              (await (async/wait-for #(= 2 (count (get-save-and-read-requests requests)))
                                     "the confirmed write starts a full read" {:signal requests$}))
              (t/is (= "no-store" (::rp/cache (meta (get-in @requests [1 1])))))
              (ptk/emit! store (checked-rename library-id lib-page lib-shape "Confirmed" "Queued")
                         ::dps/force-persist)
              (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :queue])))
                                           "one old-version edit waits behind the confirmed head"))
              (ptk/emit! store (checked-rename file-id page-id shape-id "Consumer" "Edited consumer")
                         ::dps/force-persist)
              (await (async/wait-for-store store #(= 3 (count (get-in @store [:persistence :queue])))
                                           "the consumer has a queued edit"))
              (ptk/emit! store (checked-rename library-id lib-page lib-shape "Queued" "Buffered"))
              (await (async/wait-for-store store #(= 1 (count (get-in @store [:persistence :buffer])))
                                           "another old-version edit is buffered"))
              (await (answer-reconciliation store read restored))
              (t/is (= "Restored library" (thp/shape-name store library-id lib-page lib-shape)))
              (t/is (= link (select-keys (get-in @store [:files library-id]) (keys link))))
              (t/is (= {:vern 93 :latest 45 :through 45}
                       (select-keys (get-in @store [:persistence :file-order library-id])
                                    [:vern :latest :through])))
              (t/is (= [file-id load-id page-id #{shape-id} "Edited consumer"]
                       [(:current-file-id @store) (:workspace-load-id @store) (:current-page-id @store)
                        (get-in @store [:workspace-local :selected])
                        (thp/shape-name store file-id page-id shape-id)]))
              (t/is (nil? (::modal/modal @store)))
              (await (async/wait-for #(= 3 (count (get-save-and-read-requests requests)))
                                     "the consumer can save after the replacement" {:signal requests$}))
              (t/is (= [[:update-file-v2 library-id] [:get-file library-id] [:update-file-v2 file-id]]
                       (mapv (fn [[cmd params]] [cmd (:id params)]) (get-save-and-read-requests requests))))
              (rx/push! save (thp/save-response (get-in (last (get-save-and-read-requests requests)) [1 :revn])))
              (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                           "the queue is drained"))
              (t/is (empty? (get-in @store [:persistence :buffer])))
              (t/is (= 3 (count (get-save-and-read-requests requests))))))
          (fn [cmd _]
            (->> (case cmd :update-file-v2 save :get-file read (rx/empty))
                 (rx/take 1)
                 (rx/observe-on :async)))))))))

(defn- with-confirmed-library-read
  [scenario]
  (let [save        (rx/subject)
        reads       (atom [])
        linked-file (atom nil)
        libraries   (atom [])]
    (mock/with-mocks*
      {cf/flags #{}}
      (await
       (with-persistence
         (^:async fn [{:keys [file-id store requests requests$] :as fixture}]
           (let [library-id (uuid/next)
                 page-id    (uuid/next)
                 shape-id   (uuid/next)
                 edit       (checked-rename library-id page-id shape-id "Original" "Saving")
                 restored   {:id library-id :vern 20 :revn 45
                             :data (thp/file-data page-id shape-id "Restored")}]
             (open-linked-library store file-id {:id library-id :vern 0 :revn 40
                                                 :data (thp/file-data page-id shape-id "Original")})
             (ptk/emit! store #(assoc % :workspace-load-id (uuid/next))
                        edit ::dps/force-persist)
             (await (async/wait-for #(= 1 (count (get-save-and-read-requests requests)))
                                    "the library edit is sent" {:signal requests$}))
             (rx/push! save (library-reload-answer library-id page-id))
             (await (async/wait-for #(= 2 (count (get-save-and-read-requests requests)))
                                    "the confirmed edit starts a read" {:signal requests$}))
             (t/is (true? (get-in @store [:persistence :index (:id @edit) :confirmed])))
             (await (scenario (assoc fixture :library-id library-id :page-id page-id :shape-id shape-id
                                     :entry-id (:id @edit) :read (first @reads) :reads reads :save save
                                     :restored restored :linked-file linked-file)))))
         (fn [cmd params]
           (->> (case cmd
                  :update-file-v2 save
                  :get-file (if-let [file @linked-file]
                              (do (reset! linked-file nil)
                                  (rx/of file))
                              (let [read (rx/subject)]
                                (swap! reads conj read)
                                read))
                  :unlink-file-from-library (do (reset! libraries [])
                                                (rx/of nil))
                  :get-file-libraries (rx/of @libraries)
                  :link-file-to-library (do (reset! libraries [{:id (:library-id params)
                                                                :is-indirect false}])
                                            (rx/of []))
                  :get-file-object-thumbnails (rx/of {})
                  (rx/empty))
                (rx/take 1)
                (rx/observe-on :async))))))))

(t/deftest ^:async a-library-restore-read-must-cover-the-confirmation-and-newer-revisions
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id page-id shape-id requests requests$ entry-id read reads restored]}]
       (await (answer-reconciliation store read (assoc restored :revn 43)))
       (t/is (= "Saving" (thp/shape-name store library-id page-id shape-id)))
       (t/is (= [entry-id] (vec (get-in @store [:persistence :queue]))))
       (t/is (false? (get-in @store [:persistence :reconciliations library-id :loading])))
       (ptk/emit! store (#'dps/reconcile-file library-id {:retry true}))
       (await (async/wait-for #(= 3 (count @requests)) "retry sends only a GET" {:signal requests$}))
       (ptk/emit! store (dwn/handle-library-change
                         {:type :library-change :file-id library-id :modified-at (ct/now)
                          :profile-id (uuid/next) :session-id (uuid/next) :vern 20 :revn 46 :changes []}))
       (await (async/wait-for-store store #(= 46 (get-in @store [:persistence :reconciliations library-id :minimum]))
                                    "the same read must now cover the observed revision"))
       (await (answer-reconciliation store (peek @reads) restored))
       (t/is (= "Saving" (thp/shape-name store library-id page-id shape-id)))
       (t/is (= [entry-id] (vec (get-in @store [:persistence :queue]))))
       (ptk/emit! store (#'dps/reconcile-file library-id {:retry true}))
       (await (async/wait-for #(= 4 (count @requests)) "the read retries again" {:signal requests$}))
       (rx/push! (peek @reads) (assoc restored :revn 46))
       (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                    "a fresh enough read settles the save"))
       (t/is (= "Restored" (thp/shape-name store library-id page-id shape-id)))
       (t/is (= [:update-file-v2 :get-file :get-file :get-file]
                (mapv first (get-save-and-read-requests requests))))))))

(t/deftest ^:async a-library-restore-read-does-not-cross-workspace-openings
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id file-id page-id shape-id requests entry-id read restored]}]
       (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
       (open-linked-library store file-id {:id library-id :vern 0 :revn 42
                                           :data (thp/file-data page-id shape-id "Reopened")})
       (await (answer-reconciliation store read restored))
       (await (async/settle))
       (t/is (= "Reopened" (thp/shape-name store library-id page-id shape-id)))
       (t/is (= [entry-id] (vec (get-in @store [:persistence :queue]))))
       (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))))

(t/deftest ^:async a-library-restore-read-without-data-does-not-settle-the-head
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id page-id shape-id requests entry-id read restored]}]
       (await (answer-reconciliation store read (dissoc restored :data)))
       (t/is (= "Saving" (thp/shape-name store library-id page-id shape-id)))
       (t/is (= [entry-id] (vec (get-in @store [:persistence :queue]))))
       (t/is (false? (get-in @store [:persistence :reconciliations library-id :loading])))
       (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))))

(t/deftest ^:async a-library-restore-read-cannot-install-after-losing-its-head
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id page-id shape-id requests entry-id read restored]}]
       (ptk/emit! store (#'dps/commit-persisted {:id entry-id :file-id library-id}))
       (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                    "the queue no longer has the head the read was for"))
       (await (answer-reconciliation store read restored))
       (t/is (= "Saving" (thp/shape-name store library-id page-id shape-id)))
       (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))))

(t/deftest ^:async a-detached-library-read-settles-without-reloading-the-library
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id file-id requests requests$ read restored save]}]
       (ptk/emit! store (dwl/unlink-file-from-library file-id library-id)
                  (local-commit file-id) ::dps/force-persist)
       (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :queue])))
                                    "the consumer save queues behind the confirmed library edit"))
       (await (async/wait-for #(some (comp #{:get-file-libraries} first) @requests)
                              "the library is unlinked" {:signal requests$}))
       (rx/push! read restored)
       (await (async/wait-for #(= 3 (count (get-save-and-read-requests requests)))
                              "the confirmed edit no longer blocks the consumer" {:signal requests$}))
       (rx/push! save (thp/save-response 0))
       (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                    "the consumer's save settles"))
       (t/is (not (contains? (:files @store) library-id)))
       (t/is (nil? (get-in @store [:persistence :reconciliations library-id])))
       (t/is (not-any? (comp #{:get-file-object-thumbnails} first) @requests))
       (t/is (= [[:update-file-v2 library-id] [:get-file library-id] [:update-file-v2 file-id]]
                (mapv (fn [[cmd params]] [cmd (:id params)]) (get-save-and-read-requests requests))))))))

(defn- ^:async unlink-library
  [store file-id library-id]
  (ptk/emit! store (dwl/unlink-file-from-library file-id library-id))
  (await (async/wait-for-store store #(not (contains? (:files @store) library-id))
                               "the unlink inventory removes the library")))

(defn- ^:async link-library
  [{:keys [store file-id library-id linked-file]} file]
  (let [linked (async/observe
                (->> (ptk/input-stream store)
                     (rx/filter (ptk/type? ::dwl/link-file-to-library-finished))
                     (rx/take 1)))]
    (reset! linked-file file)
    (ptk/emit! store (dwl/link-file-to-library file-id library-id))
    (await linked)
    (await (async/wait-for-store store #(= (:vern file) (get-in @store [:files library-id :vern]))
                                 "the linked version is loaded"))))

(defn- ^:async relink-library
  [{:keys [store file-id library-id] :as fixture} file]
  (await (unlink-library store file-id library-id))
  (await (link-library fixture file)))

(defn- ^:async get-library-retry
  [store]
  (await (async/wait-for-store store #(= :persistence-reconciliation-failed (get-in @store [:notification :tag]))
                               "the recovery notice offers Retry"))
  (get-in @store [:notification :links 0 :callback]))

(defn- ^:async invoke-library-retry
  [store callback]
  (await
   (mock/with-mocks*
     {st/emit! (mock/stub (fn [event] (ptk/emit! store event)))}
     (callback)
     (await (async/settle)))))

(defn- ^:async queue-consumer-save
  [store file-id]
  (ptk/emit! store (local-commit file-id) ::dps/force-persist)
  (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :queue])))
                               "the consumer save queues behind the confirmed library edit")))

(defn- ^:async settle-consumer-save
  [{:keys [store file-id requests requests$ save]}]
  (await (async/wait-for #(some (fn [[cmd params]] (and (= :update-file-v2 cmd) (= file-id (:id params))))
                                @requests)
                         "the consumer save is sent" {:signal requests$}))
  (rx/push! save (thp/save-response 0))
  (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                               "the consumer save settles")))

(t/deftest ^:async retry-after-unlink-settles-a-confirmed-library-save-without-reading
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store file-id library-id requests read] :as fixture}]
       (await (queue-consumer-save store file-id))
       (await (answer-reconciliation store read (js/Error. "Library read failed")))
       (let [retry (await (get-library-retry store))]
         (await (unlink-library store file-id library-id))
         (await (invoke-library-retry store retry))
         (t/is (nil? (get-in @store [:persistence :reconciliations library-id])))
         (t/is (nil? (:notification @store)))
         (await (settle-consumer-save fixture)))
       (t/is (not (contains? (:files @store) library-id)))
       (t/is (not-any? (comp #{:get-file-object-thumbnails} first) @requests))
       (t/is (= [[:update-file-v2 library-id] [:get-file library-id] [:update-file-v2 file-id]]
                (mapv (fn [[cmd params]] [cmd (:id params)]) (get-save-and-read-requests requests))))))))

(t/deftest ^:async an-obsolete-library-read-restarts-once-from-the-relinked-version
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store file-id library-id page-id shape-id entry-id requests requests$
                          read reads restored] :as fixture}]
       (let [path    [:persistence :reconciliations library-id]
             stale   {:before {:is-indirect false :synced-at nil}
                      :after {:is-indirect true :synced-at (js/Date.) :deleted-at (js/Date.)}}
             ;; Model the old GET's context after an inventory recovery for this link.
             attempt (assoc (get-in @store path) ::dps/library-inventory stale :linked-library-read true
                            :library-link-confirmation-id nil)]
         (ptk/emit! store #(assoc-in % path attempt))
         (await (queue-consumer-save store file-id))
         (await (relink-library fixture restored))
         (t/is (= entry-id (peek (get-in @store [:persistence :queue]))))
         (t/is (= 1 (count @reads)) "normal link loading does not start a recovery read")
         (await (answer-reconciliation store read (assoc restored :revn 90
                                                         :data (thp/file-data page-id shape-id "Obsolete"))))
         (t/is (= "Restored" (thp/shape-name store library-id page-id shape-id)))
         (await (async/wait-for #(= 2 (count @reads)) "the obsolete attempt starts a fresh GET"
                                {:signal requests$}))
         (let [next-attempt (get-in @store path)]
           (t/is (not= (:token attempt) (:token next-attempt)))
           (t/is (= (select-keys attempt [:entry-id :vern]) (select-keys next-attempt [:entry-id :vern])))
           (t/is (= (:revn restored) (:minimum next-attempt)))
           (t/is (= (get-in @store [:workspace-library-link-confirmations library-id])
                    (:library-link-confirmation-id next-attempt)))
           (t/is (some? (:library-link-confirmation-id next-attempt))
                 "the attempt uses the new link confirmation")
           (t/is (not-any? #(contains? next-attempt %)
                           [::dps/library-inventory :linked-library-read :history-proof]))
           (ptk/emit! store (#'dps/reconciliation-result library-id attempt (assoc restored :revn 100)))
           (await (async/settle))
           (t/is (= next-attempt (get-in @store path)) "a retired token cannot settle or restart the new attempt"))
         (t/is (= entry-id (peek (get-in @store [:persistence :queue]))))
         (await (answer-reconciliation store (peek @reads) restored))
         (t/is (false? (get-in @store [:files library-id :is-indirect])))
         (t/is (nil? (get-in @store [:files library-id :synced-at])))
         (await (settle-consumer-save fixture))
         (t/is (nil? (get-in @store path)))
         (t/is (= [[:update-file-v2 library-id] [:get-file library-id "no-store"]
                   [:get-file library-id "no-store"] [:get-file library-id "no-store"] [:update-file-v2 file-id]]
                  (mapv (fn [[cmd params]]
                          (cond-> [cmd (:id params)]
                            (::rp/cache (meta params)) (conj (::rp/cache (meta params)))))
                        (get-save-and-read-requests requests)))))))))

(t/deftest ^:async obsolete-library-retry-callbacks-do-not-change-the-active-wait
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store file-id library-id entry-id requests$ read reads]}]
       (await (answer-reconciliation store read (js/Error. "First read failed")))
       (let [first-retry (await (get-library-retry store))]
         (await (invoke-library-retry store first-retry))
         (await (async/wait-for #(= 2 (count @reads)) "the manual retry starts" {:signal requests$}))
         (await (answer-reconciliation store (peek @reads) (js/Error. "Retry failed")))
         (let [retry  (await (get-library-retry store))
               notice (:notification @store)]
           (t/is (not= first-retry retry))
           (await (invoke-library-retry store first-retry))
           (t/is (= 2 (count @reads)))
           (t/is (= notice (:notification @store)))
           (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
           (await (unlink-library store file-id library-id))
           (await (invoke-library-retry store retry))
           (t/is (= [entry-id] (vec (get-in @store [:persistence :queue]))))
           (t/is (= notice (:notification @store)))
           (t/is (= 2 (count @reads)))))))))

(t/deftest ^:async an-obsolete-library-error-restarts-but-a-current-error-needs-retry
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id entry-id requests$ read reads restored] :as fixture}]
       (await (relink-library fixture restored))
       (await (answer-reconciliation store read (js/Error. "Obsolete library read failed")))
       (await (async/wait-for #(= 2 (count @reads)) "the obsolete error starts a fresh GET" {:signal requests$}))
       (await (answer-reconciliation store (peek @reads) (js/Error. "The current library read failed")))
       (await (get-library-retry store))
       (await (async/settle))
       (t/is (= 2 (count @reads)))
       (t/is (= entry-id (peek (get-in @store [:persistence :queue]))))
       (t/is (false? (get-in @store [:persistence :reconciliations library-id :loading])))))))

(t/deftest ^:async library-retry-does-not-rearm-the-automatic-read
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store file-id library-id requests requests$ read reads restored] :as fixture}]
       (let [second-link (assoc restored :vern 21 :revn 46)
             third-link  (assoc restored :vern 22 :revn 47)]
         (await (queue-consumer-save store file-id))
         (await (relink-library fixture restored))
         (await (answer-reconciliation store read restored))
         (await (async/wait-for #(= 2 (count @reads)) "the automatic GET starts" {:signal requests$}))
         (await (relink-library fixture second-link))
         (await (answer-reconciliation store (peek @reads) second-link))
         (let [retry (await (get-library-retry store))]
           (t/is (= 2 (count @reads)))
           (await (invoke-library-retry store retry)))
         (await (async/wait-for #(= 3 (count @reads)) "the manual Retry starts" {:signal requests$}))
         (await (relink-library fixture third-link))
         (await (answer-reconciliation store (peek @reads) third-link))
         (let [retry (await (get-library-retry store))]
           (t/is (= 3 (count @reads)) "a second stale read does not grant another automatic GET")
           (t/is (= (:revn third-link) (get-in @store [:persistence :reconciliations library-id :minimum])))
           (await (invoke-library-retry store retry)))
         (await (async/wait-for #(= 4 (count @reads)) "Retry starts another manual read" {:signal requests$}))
         (await (answer-reconciliation store (peek @reads) third-link))
         (await (settle-consumer-save fixture))
         (t/is (= [library-id file-id]
                  (into [] (keep (fn [[cmd params]] (when (= :update-file-v2 cmd) (:id params)))) @requests))))))))

(t/deftest ^:async a-relinked-library-read-keeps-the-accumulated-minimum-and-cannot-restore-the-old-version
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store file-id library-id entry-id requests$ read reads restored] :as fixture}]
       (let [path [:persistence :reconciliations library-id]]
         (await (queue-consumer-save store file-id))
         (ptk/emit! store (dwn/handle-library-change
                           {:type :library-change :file-id library-id :modified-at (ct/now)
                            :profile-id (uuid/next) :session-id (uuid/next) :vern 20 :revn 60 :changes []}))
         (await (async/wait-for-store store #(= 60 (:minimum (get-in @store path))) "WebSocket raises the minimum"))
         (await (relink-library fixture restored))
         (await (answer-reconciliation store read restored))
         (await (async/wait-for #(= 2 (count @reads)) "the automatic GET starts" {:signal requests$}))
         (t/is (= 60 (:minimum (get-in @store path))))
         (await (answer-reconciliation store (peek @reads) (assoc restored :revn 59)))
         (let [retry (await (get-library-retry store))]
           (t/is (= (:revn restored) (get-in @store [:files library-id :revn])))
           (t/is (= entry-id (peek (get-in @store [:persistence :queue]))))
           (await (invoke-library-retry store retry)))
         (await (async/wait-for #(= 3 (count @reads)) "Retry sends a new GET" {:signal requests$}))
         (await (answer-reconciliation store (peek @reads) (assoc restored :vern 0 :revn 61)))
         (let [retry (await (get-library-retry store))]
           (t/is (= (:vern restored) (get-in @store [:files library-id :vern])))
           (t/is (= entry-id (peek (get-in @store [:persistence :queue]))))
           (await (invoke-library-retry store retry)))
         (await (async/wait-for #(= 4 (count @reads)) "Retry sends a fresh GET" {:signal requests$}))
         (await (answer-reconciliation store (peek @reads) (assoc restored :revn 60)))
         (await (settle-consumer-save fixture)))))))

(defn- ^:async edit-library
  [{:keys [store library-id page-id shape-id]} from to]
  (let [commit    (volatile! nil)
        committed (async/observe
                   (->> (ptk/input-stream store)
                        (rx/filter (ptk/type? ::dch/commit))
                        (rx/filter #(= library-id (:file-id @%)))
                        (rx/take 1))
                   :on-next #(vreset! commit @%))]
    (ptk/emit! store (dch/commit-changes {:file-id library-id
                                          :redo-changes [(thp/rename page-id shape-id to)]
                                          :undo-changes [(thp/rename page-id shape-id from)]}))
    (await committed)
    (let [{:keys [id undo-group file-vern]} @commit]
      (ptk/emit! store (dwu/append-undo (assoc (thp/undo-entry commit)
                                               :translation false :origins #{[library-id file-vern undo-group]})
                                        false))
      id)))

(defn- get-library-posts
  [requests library-id]
  (into [] (keep (fn [[cmd params]]
                   (when (and (= :update-file-v2 cmd) (= library-id (:id params)))
                     params)))
        @requests))

(t/deftest ^:async a-fresh-library-read-replays-only-edits-of-the-relinked-version
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id page-id shape-id entry-id requests requests$ save
                          read reads restored] :as fixture}]
       (await (edit-library fixture "Saving" "Old queued edit"))
       (ptk/emit! store ::dps/force-persist)
       (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :queue]))) "the old edit queues"))
       (await (relink-library fixture restored))
       (await (answer-reconciliation store read restored))
       (await (async/wait-for #(= 2 (count @reads)) "the automatic GET starts" {:signal requests$}))
       (let [queued-id (await (edit-library fixture "Restored" "New queued edit"))
             posts     #(get-library-posts requests library-id)]
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for-store store #(= 3 (count (get-in @store [:persistence :queue]))) "the new edit queues"))
         (let [buffered-id (await (edit-library fixture "New queued edit" "New buffered edit"))]
           (await (async/wait-for-store store #(= [buffered-id] (mapv :id (get-in @store [:persistence :buffer])))
                                        "a later edit of the new version is buffered"))
           (await (answer-reconciliation store (peek @reads) restored))
           (t/is (= "New buffered edit" (thp/shape-name store library-id page-id shape-id)))
           (await (async/wait-for #(= 2 (count (posts))) "the runner skips the old entry and sends the new edit"
                                  {:signal requests$}))
           (ptk/emit! store ::dps/force-persist)
           (let [{:keys [revn vern]} (peek (posts))]
             (rx/push! save (thp/save-response revn vern)))
           (await (async/wait-for #(= 3 (count (posts))) "the buffered edit also saves" {:signal requests$}))
           (let [{:keys [revn vern]} (peek (posts))]
             (rx/push! save (thp/save-response revn vern)))
           (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store)) "the queue drains"))
           (t/is (= [[0 [entry-id]] [20 [queued-id]] [20 [buffered-id]]]
                    (mapv (fn [{:keys [vern commits]}] [vern (mapv :commit-id commits)]) (posts))))))))))

(t/deftest ^:async a-library-read-of-a-third-version-must-advance-the-revision-and-cuts-obsolete-undo
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id page-id shape-id requests requests$ read reads restored] :as fixture}]
       (await (relink-library fixture restored))
       (await (answer-reconciliation store read restored))
       (await (async/wait-for #(= 2 (count @reads)) "the automatic GET starts" {:signal requests$}))
       (await (edit-library fixture "Restored" "An edit of the linked version"))
       (t/is (= 1 (count (get-in @store [:workspace-undo :items]))))
       (let [third (assoc restored :vern 29 :data (thp/file-data page-id shape-id "Third version"))]
         (await (answer-reconciliation store (peek @reads) third))
         (let [retry (await (get-library-retry store))]
           (t/is (= "An edit of the linked version" (thp/shape-name store library-id page-id shape-id)))
           (await (invoke-library-retry store retry)))
         (await (async/wait-for #(= 3 (count @reads)) "Retry checks the third version again" {:signal requests$}))
         (await (answer-reconciliation store (peek @reads) (update third :revn inc)))
         (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                      "the replacement retires the old library edits"))
         (t/is (= "Third version" (thp/shape-name store library-id page-id shape-id)))
         (t/is (= 29 (get-in @store [:files library-id :vern])))
         (t/is (empty? (get-in @store [:workspace-undo :items])))
         (t/is (empty? (get-in @store [:persistence :buffer])))
         (t/is (= 1 (count (get-library-posts requests library-id)))))))))

(t/deftest ^:async a-failed-library-replay-keeps-the-visible-edits-and-offers-retry
  (await
   (with-confirmed-library-read
     (^:async fn [{:keys [store library-id entry-id requests requests$ read reads restored] :as fixture}]
       (await (relink-library fixture restored))
       (await (answer-reconciliation store read restored))
       (await (async/wait-for #(= 2 (count @reads)) "the automatic GET starts" {:signal requests$}))
       (let [buffered-id (await (edit-library fixture "Restored" "Unsaved rename"))]
         (await (async/wait-for-store store #(= [buffered-id] (mapv :id (get-in @store [:persistence :buffer])))
                                      "the new edit is buffered"))
         (let [before (select-keys @store [:files :workspace-undo])
               queue  (select-keys (:persistence @store) [:index :queue :buffer])]
           (await
            (mock/with-mocks*
              {cpc/process-file-changes (mock/stub (fn [_ _ _] (throw (js/Error. "Unable to replay the local edit"))))}
              (await (answer-reconciliation store (peek @reads) restored))
              (await (get-library-retry store))))
           (t/is (= before (select-keys @store [:files :workspace-undo])))
           (t/is (= queue (select-keys (:persistence @store) [:index :queue :buffer])))
           (t/is (= entry-id (peek (get-in @store [:persistence :queue]))))
           (t/is (= 1 (count (get-library-posts requests library-id))))))))))

(defn- ^:async flush-and-settle
  [store]
  (ptk/emit! store ::dps/force-persist)
  (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store)) "pending edits are saved")))

(t/deftest ^:async rejecting-one-file-of-an-undo-compensates-the-file-already-saved
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store response answers requests requests$]}]
       (let [library-id (uuid/next)
             page-id    (uuid/next)
             shape-id   (uuid/next)
             group      (uuid/next)
             edited     (fn [id from to]
                          (let [entry (thp/undo-entry (thp/rename-commit id page-id shape-id from to))]
                            (dwu/append-undo (assoc entry :undo-group group) false)))
             cursor     #(get-in @store [:workspace-undo :index])
             names      #(mapv (fn [id] (thp/shape-name store id page-id shape-id)) [file-id library-id])]
         (ptk/emit! store
                    (thp/open-file-with-library file-id library-id page-id
                                                (thp/file-data page-id shape-id "Design edit")
                                                (thp/file-data page-id shape-id "Library edit"))
                    #(assoc-in % [:files library-id :library-of] file-id)
                    (edited file-id "Design original" "Design edit")
                    (edited library-id "Library original" "Library edit")
                    dwu/undo)
         (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :buffer])))
                                      "both undo commits are buffered"))
         (t/is (= ["Design original" "Library original"] (names)))
         (t/is (= -1 (cursor)))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the library undo sends first" {:signal requests$}))
         (t/is (= library-id (get-in @requests [0 1 :id])))
         (await (thp/answer! response answers (thp/save-response 0)))
         (await (async/wait-for #(= 2 (count @requests)) "the design undo sends next" {:signal requests$}))
         (let [saved    (get-in @requests [0 1 :commits 0])
               rejected (get-in @requests [1 1 :commits 0])]
           (t/is (= (:undo-group saved) (:undo-group rejected)))
           (t/is (not= group (:undo-group saved)))
           (await (thp/answer! response answers (thp/rejection (:commit-id rejected)))))
         (await (async/wait-for-store store #(= 1 (cursor)) "rollback restores the original history boundary"))
         (t/is (= ["Design edit" "Library edit"] (names)))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 3 (count @requests)) "compensation saves to the library" {:signal requests$}))
         (t/is (= library-id (get-in @requests [2 1 :id])))
         (t/is (= [(thp/rename page-id shape-id "Library edit")]
                  (get-in @requests [2 1 :commits 0 :changes])))
         (await (thp/answer! response answers (thp/save-response 1)))
         (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store)) "the queue settles")))))))

(t/deftest ^:async a-library-restored-notice-retains-independent-history-in-other-files
  (let [team-id    (uuid/next)
        library-id (uuid/next)
        other-id   (uuid/next)
        page-id    (uuid/next)
        shape-id   (uuid/next)
        group      (uuid/next)
        file-data  (fn [name] (thp/file-data page-id shape-id name))
        restored   {:id library-id :vern 3 :revn 2 :data (file-data "Restored")}]
    (await
     (mock/with-mocks*
       {cf/flags #{}}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests]}]
            (let [rename   (fn [target from to & [group]]
                             (dch/commit-changes {:file-id target :undo-group group
                                                  :redo-changes [(thp/rename page-id shape-id to)]
                                                  :undo-changes [(thp/rename page-id shape-id from)]}))
                  index    #(get-in @store [:workspace-undo :index])
                  names    #(mapv (fn [id] (thp/shape-name store id page-id shape-id))
                                  [file-id library-id other-id])]
              (open-catch-up-file store file-id (uuid/next) page-id (file-data "Design") 0)
              (open-linked-library store file-id {:id library-id :revn 0 :vern 0 :library-link-id (uuid/next)
                                                  :data (file-data "Library")})
              (open-linked-library store file-id {:id other-id :revn 0 :vern 0 :library-link-id (uuid/next)
                                                  :data (file-data "Other")})
              ;; The mixed action writes a different attribute of the design
              ;; object, so the later ordinary rename has no dependency on it.
              (ptk/emit! store #(assoc % :current-team-id team-id)
                         (tohs/watch-undo-stack)
                         (dch/commit-changes {:undo-group group
                                              :redo-changes [(thp/set-attr page-id shape-id :opacity 0.6)]
                                              :undo-changes [(thp/set-attr page-id shape-id :opacity nil)]})
                         (rename library-id "Library" "Library edit" group)
                         (rename file-id "Design" "Design edit")
                         (rename other-id "Other" "Other edit"))
              (await (async/wait-for-store store #(= 3 (index)) "all four contributions are in history"))
              (await (flush-and-settle store))
              (t/is (= 1 (count (get-library-posts requests library-id))))
              (ptk/emit! store (dwn/handle-library-restored {:type :library-restored :topic team-id
                                                             :file-id library-id :revn 2 :vern 3}))
              (await (async/wait-for-store store #(= 3 (get-in @store [:files library-id :vern]))
                                           "the notice installs the library with no save in flight"))
              (t/is (= ["Design edit" "Restored" "Other edit"] (names)))
              (t/is (= 0.6 (thp/shape-attr store file-id page-id shape-id :opacity)))
              (t/is (= 1 (index)))
              (ptk/emit! store dwu/undo)
              (await (async/wait-for-store store #(= ["Design edit" "Restored" "Other"] (names))
                                           "the independent library entry can be undone"))
              (ptk/emit! store (dwu/undo-to-index -1))
              (await (async/wait-for-store store #(= ["Design" "Restored" "Other"] (names))
                                           "History undoes the independent design rename"))
              (ptk/emit! store (dwu/undo-to-index 1))
              (await (async/wait-for-store store #(= ["Design edit" "Restored" "Other edit"] (names))
                                           "History redoes both independent entries"))
              (await (flush-and-settle store))
              (t/is (= 1 (count (get-library-posts requests library-id))))))
          (fn [cmd {:keys [revn vern]}]
            (->> (case cmd
                   :update-file-v2 (rx/of (thp/save-response revn vern))
                   :get-file (rx/of restored)
                   (rx/empty))
                 (rx/observe-on :async)))))))))

(t/deftest ^:async a-library-restore-cuts-only-the-saved-component-action
  (let [read       (rx/subject)
        reload     (atom nil)
        init-event (fn [type] (mock/stub (fn [& _] (ptk/data-event type {}))))]
    (await
     (mock/with-mocks*
       {cf/flags                     #{}
        dw/initialize-file           (init-event ::file-requested)
        dcmt/retrieve-comment-threads (init-event ::threads-requested)
        dcmt/fetch-profiles          (init-event ::profiles-requested)
        df/fetch-fonts               (init-event ::fonts-requested)}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$]}]
            (let [library    (-> (cthf/sample-file :library)
                                 (ctho/add-simple-component :component :main :main-child)
                                 (assoc :vern 0 :revn 39))
                  consumer   (-> (cthf/sample-file nil :id file-id)
                                 (cthc/instantiate-component :component :copy :library library
                                                             :children-labels [:copy-child])
                                 (cths/update-shape :copy-child :opacity 0.6)
                                 (cths/add-sample-shape :unrelated :name "Unrelated"))
                  library-id (:id library)
                  lib-page   (cthf/current-page-id library)
                  main-child (cthi/id :main-child)
                  copy-id    (cthi/id :copy)
                  copy-child (cthi/id :copy-child)
                  page-id    (cthf/current-page-id consumer)
                  shape-id   (cthi/id :unrelated)
                  group      (uuid/next)
                  rename     (fn [from to]
                               (dch/commit-changes {:redo-changes [(thp/rename page-id shape-id to)]
                                                    :undo-changes [(thp/rename page-id shape-id from)]}))
                  get-name   #(thp/shape-name store file-id page-id shape-id)
                  undo       #(:workspace-undo @store)]
              (ptk/emit! store (dw/initialize-workspace (uuid/next) file-id))
              (open-catch-up-file store file-id (:workspace-load-id @store) page-id (:data consumer) 0)
              (open-linked-library store file-id library)
              ;; This fixture installs the file directly, without a bundle.
              (ptk/emit! store (dw/initialize-edit-watchers)
                         #(assoc-in % [:workspace-local :selected] #{copy-id})
                         (rename "Unrelated" "Earlier"))
              (await (async/wait-for-store store #(= 1 (count (:items (undo)))) "the first undo entry is recorded"))
              (await (flush-and-settle store))
              (ptk/emit! store (dwl/update-component copy-id group))
              (await (async/wait-for-store store #(= 3 (count (:items (undo))))
                                           "updating the component records both commits"))
              (await (flush-and-settle store))
              (t/is (= [group group] (mapv :undo-group (rest (:items (undo))))))
              (t/is (= 0.6 (thp/shape-attr store library-id lib-page main-child :opacity)))
              (t/is (nil? (thp/shape-attr store file-id page-id copy-child :touched)))
              (t/is (= #{[file-id 2] [library-id 40]}
                       (into #{} (map (fn [[_ {:keys [id revn]}]] [id (inc revn)]))
                             (drop 1 (get-save-and-read-requests requests))))
                    "both sides of the component action are already saved")
              (ptk/emit! store (rename "Earlier" "Later"))
              (await (async/wait-for-store store #(= 4 (count (:items (undo)))) "the later edit is recorded"))
              (await (flush-and-settle store))
              (let [consumer-before (get-in @store [:files file-id :data])
                    independent     ((juxt first peek) (:items (undo)))
                    n               (count (get-save-and-read-requests requests))]
                (reset! reload (library-reload-answer library-id lib-page))
                (ptk/emit! store (dch/commit-changes {:file-id library-id :save-undo? false
                                                      :redo-changes [(thp/rename lib-page main-child "Saved")]
                                                      :undo-changes []})
                           ::dps/force-persist)
                (await (async/wait-for #(= (+ n 2) (count (get-save-and-read-requests requests)))
                                       "another confirmed library save starts a read" {:signal requests$}))
                (reset! reload nil)
                (rx/push! read (assoc library :vern 99 :revn 45))
                (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                             "the restore settles the library save"))
                (t/is (= independent (:items (undo))) "both independent renames remain in history")
                (t/is (= 1 (:index (undo))))
                (t/is (= consumer-before (get-in @store [:files file-id :data])))
                (t/is (= #{copy-id} (get-in @store [:workspace-local :selected])))
                (t/is (empty? (get-in @store [:persistence :buffer])) "the cut makes no compensating edits")
                (t/is (= (+ n 2) (count (get-save-and-read-requests requests))))
                (ptk/emit! store dwu/undo)
                (await (async/wait-for-store store #(= "Earlier" (get-name)) "undo can still run the later edit"))
                (t/is (= 0 (:index (undo))))
                (ptk/emit! store dwu/undo)
                (await (async/wait-for-store store #(= "Unrelated" (get-name)) "undo can still run the earlier edit"))
                (t/is (= -1 (:index (undo))))
                (ptk/emit! store (dwu/undo-to-index 1))
                (await (async/wait-for-store store #(= "Later" (get-name)) "History can redo both renames"))
                (ptk/emit! store dwu/redo)
                (await (async/settle))
                (t/is (= "Later" (get-name)) "there is no further redo")
                (t/is (= independent (:items (undo))))
                (t/is (nil? (thp/shape-attr store file-id page-id copy-child :touched)))
                (await (flush-and-settle store))
                (t/is (= 2 (count (get-library-posts requests library-id)))
                      "neither undo nor redo sends any obsolete library changes"))))
          (fn [cmd {:keys [revn vern]}]
            (->> (case cmd
                   :update-file-v2 (rx/of (or @reload (thp/save-response revn vern)))
                   :get-file (rx/take 1 read)
                   (rx/empty))
                 (rx/observe-on :async)))))))))

(t/deftest ^:async a-reload-hint-does-not-read-when-all-old-predecessors-already-applied
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [page-id (uuid/next)
             shape-id (uuid/next)
             peer (uuid/next)
             edit (checked-rename file-id page-id shape-id "Original" "Saved")
             prior (mapv (fn [revn]
                           (revision-row file-id revn peer [{:type :mod-page :id page-id :name (str "Page " revn)}]))
                         [41 42 43])]
         (open-catch-up-file store file-id (uuid/next) page-id (thp/file-data page-id shape-id "Original") 40)
         (ptk/emit! store edit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
         (doseq [row prior]
           (ptk/emit! store (dps/apply-remote-message (file-message file-id peer row) nil))
           (await (async/wait-for-store store #(= (:revn row) (get-in @store [:files file-id :revn]))
                                        "the exact predecessor is applied")))
         (rx/push! response (assoc (thp/save-response 43) :recovery (thp/recovery :reload 40 prior)))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the proven base settles without a read"))
         (t/is (= [44 "Page 43" "Saved"]
                  [(get-in @store [:files file-id :revn])
                   (get-in @store [:files file-id :data :pages-index page-id :name])
                   (thp/shape-name store file-id page-id shape-id)]))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

(t/deftest ^:async a-reload-hint-goes-straight-to-uncached-reading-and-never-reposts
  (let [timers (atom [])
        save (rx/subject)
        failed-read (rx/subject)
        fresh-read (rx/subject)
        reads (atom 0)]
    (await
     (mock/with-mocks*
       {cf/flags #{}
        rx/timer (mock/stub (fn [ms] (swap! timers conj ms) (rx/subject)))}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id store requests requests$]}]
            (let [page-id (uuid/next)
                  shape-id (uuid/next)
                  peer (uuid/next)
                  edit (checked-rename file-id page-id shape-id "Original" "Saved")
                  prior (mapv (fn [revn]
                                (revision-row file-id revn peer [{:type :mod-page :id page-id :name (str "Page " revn)}]))
                              [41 42 43])]
              (open-catch-up-file store file-id (uuid/next) page-id (thp/file-data page-id shape-id "Original") 40)
              (ptk/emit! store edit ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
              (rx/push! save (assoc (thp/save-response 43) :recovery (thp/recovery :reload 40 prior)))
              (await (async/wait-for #(= 2 (count @requests)) "the full read does not await WebSocket"
                                     {:signal requests$}))
              (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))
              (t/is (not-any? #{@#'dps/unseen-changes-timeout-ms} @timers))
              (t/is (true? (get-in @store [:persistence :index (:id @edit) :confirmed])))
              (rx/push! failed-read nil)
              (await (async/wait-for-store store
                                           #(false? (get-in @store [:persistence :reconciliations file-id :loading]))
                                           "the failed read preserves the confirmed head"))
              (t/is (= [(:id @edit)] (vec (get-in @store [:persistence :queue]))))
              (ptk/emit! store (#'dps/reconcile-file file-id {:retry true}))
              (await (async/wait-for #(= 3 (count @requests)) "only the full read is retried" {:signal requests$}))
              (t/is (= ["no-store" "no-store"] (mapv (comp ::rp/cache meta second) (rest @requests))))
              (rx/push! fresh-read {:id file-id :vern 0 :revn 44 :data (thp/file-data page-id shape-id "Stored")})
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "a fresh copy settles the head"))
              (t/is (= "Stored" (thp/shape-name store file-id page-id shape-id)))
              (t/is (= [:update-file-v2 :get-file :get-file] (mapv first @requests)))))
          (fn [cmd _]
            (->> (case cmd
                   :update-file-v2 save
                   :get-file (if (= 1 (swap! reads inc)) failed-read fresh-read)
                   (rx/empty))
                 (rx/take 1)
                 (rx/observe-on :async)))))))))

(defn- repair-answer
  ([revn repair prior]
   (repair-answer revn :after-edit repair prior))
  ([revn position repair prior]
   (let [row {:id (uuid/next) :revn (inc revn)}]
     {:revn revn
      :vern 0
      :repair (assoc row :position position :changes repair)
      :written [(thp/written-row :edit row)]
      :recovery (if (seq prior) (thp/recovery :wait 0 prior) {:mode :none})})))

(defn- repair-before-edit-answer
  [repair]
  {:revn 0
   :vern 0
   :written [(thp/written-row :repair repair)
             {:id (uuid/next) :revn 2 :kind :edit}]
   :recovery {:mode :none}})

(defn- ^:async check-media-relink
  [partial]
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store requests requests$ response]}]
       (let [page-id   (uuid/next)
             shape-id  (uuid/next)
             fills     (fn [] [{:fill-image {:id (uuid/next) :width 10 :height 10 :mtype "image/png"}}])
             source    (fills)
             final     (fills)
             data      #(assoc-in (thp/file-data page-id shape-id "Original")
                                  [:pages-index page-id :objects shape-id :fills] %)
             edit      (thp/attr-commit file-id page-id shape-id :fills [] source)
             rejected  (thp/rename-commit file-id page-id shape-id "Original" "Rejected")
             answer    (if partial
                         (thp/partial-rejection 0 (:id @rejected))
                         (thp/save-response 0))]
         (ptk/emit! store (thp/open-file file-id page-id (data source)) edit)
         (when partial (ptk/emit! store rejected))
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(seq @requests) "send the edit" {:signal requests$}))
         (rx/push! response (assoc answer :media-relinked true))
         (await (async/wait-for #(= 2 (count @requests)) "read the final image" {:signal requests$}))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))
         (t/is (= "no-store" (::rp/cache (meta (second (peek @requests))))))
         (rx/push! response {:id file-id :vern 0 :revn 1 :data (data final)})
         (await (wait-for-move-save store))
         (t/is (= final (thp/shape-attr store file-id page-id shape-id :fills)))
         (t/is (not= dps/file-repaired-tag (get-in @store [:notification :tag])))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests))))))))

(t/deftest ^:async a-media-relink-without-repair-reads-the-final-image-id
  (await (check-media-relink false)))

(t/deftest ^:async a-partial-media-relink-without-repair-reads-the-final-image-id
  (await (check-media-relink true)))

(t/deftest media-relink-needs-a-write-but-does-not-invalidate-its-acknowledgement
  (let [id     (uuid/next)
        params {:revn 0 :vern 0 :commits [{:commit-id id :changes [{}]}]}]
    (t/is (not (order/valid-save-response? params (assoc (thp/rejection id) :media-relinked true))))
    (t/is (order/valid-save-response? params (assoc (thp/save-response 0) :media-relinked true)))))

(t/deftest ^:async a-fallback-save-with-relinked-media-reads-the-final-image-id
  (let [save (rx/subject)
        read (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (let [page-id    (uuid/next)
               shape-id   (uuid/next)
               source-id  (uuid/next)
               final-id   (uuid/next)
               fills      (fn [id] [{:fill-image {:id id :width 10 :height 10 :mtype "image/png"}}])
               data       #(assoc-in (thp/file-data page-id shape-id %1)
                                     [:pages-index page-id :objects shape-id :fills] (fills %2))
               edit       (thp/attr-commit file-id page-id shape-id :fills [] (fills source-id))
               buffered   (thp/rename-commit file-id page-id shape-id "Original" "Buffered")
               answer     (repair-answer 0 :before-edit [(thp/set-attr page-id shape-id :opacity 0.7)] [])
               repair-msg (assoc (file-message file-id repair-session-id (:repair answer)) :repaired true)]
           (ptk/emit! store (thp/open-file file-id page-id (data "Original" source-id))
                      edit ::dps/force-persist)
           (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
           (ptk/emit! store #(assoc-in % [:files file-id :data :pages-index page-id :objects shape-id :name] "Buffered")
                      buffered)
           (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer])) "the next edit is buffered"))
           (rx/push! save (assoc answer :media-relinked true))
           (await (async/wait-for #(= :get-file (first (peek @requests))) "the accepted edit needs a read"
                                  {:signal requests$}))
           (rx/push! read {:id file-id :vern 0 :revn 1
                           :data (assoc-in (data "Original" final-id)
                                           [:pages-index page-id :objects shape-id :opacity] 0.7)})
           (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                        "the read settles the confirmed save"))
           (t/is (= (fills final-id) (thp/shape-attr store file-id page-id shape-id :fills)))
           (t/is (= "Buffered" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= dps/file-repaired-tag (get-in @store [:notification :tag]))
                 "the HTTP fallback announces the repair")
           (ptk/emit! store (ntf/hide :tag dps/file-repaired-tag) (dwn/handle-file-change repair-msg))
           (await (async/settle))
           (t/is (nil? (:notification @store)) "the later WebSocket row does not announce it again")
           (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))
       (fn [cmd _]
         (->> (case cmd :update-file-v2 save :get-file read (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(defn- open-with-new-child
  "Opens a page whose root holds `shape-id` and the new child `child`, as
  the local data does once the user adds it."
  [store file-id session-id page-id shape-id child]
  (ptk/emit! store
             (thp/open-file file-id page-id
                            (thp/add-shape (thp/file-data page-id shape-id "S") page-id child))
             #(assoc % :session-id session-id)))

(t/deftest ^:async a-repair-in-the-save-answer-goes-after-the-save-and-before-buffered-edits
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response requests requests$ store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             local    (thp/rename-commit file-id page-id shape-id "Original" "Saved")
             buffered (thp/rename-commit file-id page-id shape-id "Saved" "Buffered")
             repair   [(thp/rename page-id shape-id "Repaired")
                       (thp/set-attr page-id shape-id :opacity 0.7)]]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saved"))
                    local ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Buffered"))
                    buffered)
         (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                      "the second edit is still buffered"))
         (rx/push! response (repair-answer 0 repair []))
         (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                      "the repair needs no WebSocket echo"))
         (t/is (= :update-file-v2 (ffirst @requests)))
         (t/is (= "Buffered" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [(:id @buffered)] (mapv :id (get-in @store [:persistence :buffer]))))
         (t/is (= 1 (get-in @store [:files file-id :revn])))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (t/is (= 0.7 (thp/shape-attr store file-id page-id shape-id :opacity))
               "the repair changed the view without entering the save queue"))))))

(t/deftest ^:async an-inline-repair-before-the-save-goes-under-the-new-child
  (await
   (with-persistence
     (^:async fn [{:keys [file-id session-id response answers requests requests$ store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             child    (cts/setup-shape {:id (uuid/next) :type :rect :name "New"
                                        :parent-id uuid/zero :frame-id uuid/zero})
             edit     (add-child-commit file-id page-id child)
             answer   (repair-answer 0 :before-edit [(set-root-children page-id [shape-id])] [])]
         (open-with-new-child store file-id session-id page-id shape-id child)
         (ptk/emit! store edit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the new child is sent" {:signal requests$}))
         (await (thp/answer! response answers answer))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the HTTP answer alone settles the save"))
         (t/is (= [shape-id (:id child)] (root-children store file-id page-id)))
         (t/is (= 1 (get-in @store [:persistence :file-order file-id :through])))
         (t/is (= {1 (get-in answer [:repair :id])}
                  (get-in @store [:persistence :file-order file-id :seen])))
         (t/is (= [:update-file-v2] (mapv first @requests)))
         (t/is (= dps/file-repaired-tag (get-in @store [:notification :tag]))))))))

(t/deftest ^:async an-inline-repair-before-a-partial-save-replays-only-the-live-prefix
  (await
   (with-persistence
     (^:async fn [{:keys [file-id session-id response answers requests requests$ store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             child    (cts/setup-shape {:id (uuid/next) :type :rect :name "New"
                                        :parent-id uuid/zero :frame-id uuid/zero})
             prefix   (add-child-commit file-id page-id child)
             rejected (thp/rename-commit file-id page-id shape-id "S" "Rejected")
             undo     {:items [(thp/undo-entry prefix) (thp/undo-entry rejected)] :index 1}
             links    [{:label "Download report" :callback (fn [])}]
             answer   (merge (repair-answer 0 :before-edit [(set-root-children page-id [shape-id])] [])
                             (select-keys (thp/rejection (:id @rejected)) [:rejected]))]
         (open-with-new-child store file-id session-id page-id shape-id child)
         (ptk/emit! store #(-> %
                               (assoc :workspace-undo undo)
                               (assoc-in [:files file-id :data :pages-index page-id :objects shape-id :name] "Rejected"))
                    prefix rejected ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "both commits are sent" {:signal requests$}))
         (t/is (= [(:id @prefix) (:id @rejected)] (mapv :commit-id (get-in @requests [0 1 :commits]))))
         (await
          (mock/with-mocks*
            {errors/flash (fn [& {:keys [tag]}]
                            (js/Promise.
                             (fn [resolve _]
                               (ts/schedule
                                (fn []
                                  (ptk/emit! store
                                             (ntf/show {:tag tag :links links :type :toast :level :warning}))
                                  (resolve nil))))))}
            (await (thp/answer! response answers answer))
            (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                         "the accepted prefix settles after rollback"))
            (await (async/settle))))
         (t/is (= "S" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [shape-id (:id child)] (root-children store file-id page-id)))
         (t/is (= [(thp/undo-entry prefix)] (get-in @store [:workspace-undo :items])))
         (t/is (= dps/repaired-rejected-tag (get-in @store [:notification :tag])))
         (t/is (= links (get-in @store [:notification :links])))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

(t/deftest ^:async an-inline-repair-does-not-compensate-a-confirmed-prefix-of-the-rejected-group
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store response answers requests requests$ failures]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             path     [:files file-id :data :pages-index page-id :objects shape-id :name]
             prefix   (thp/rename-commit file-id page-id shape-id "Original" "Saved")
             suffix   (ptk/data-event ::dch/commit
                                      (assoc @(thp/rename-commit file-id page-id shape-id "Saved" "Rejected")
                                             :undo-group (:undo-group @prefix)))
             answer   (merge (repair-answer 0 :before-edit
                                            [(thp/set-attr page-id shape-id :opacity 0.7)] [])
                             (select-keys (thp/rejection (:id @suffix)) [:rejected]))]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Original"))
                    #(assoc-in % path "Rejected") prefix suffix ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the group is sent" {:signal requests$}))
         (await (thp/answer! response answers answer))
         (await (async/wait-for #(= :get-file (first (peek @requests))) "the save needs reconciliation"
                                {:signal requests$}))
         (t/is (= "Rejected" (get-in @store path)) "no inverse applied to the old view")
         (t/is (= 1 (:kept-saved (ex-data (first @failures)))))
         (await (thp/answer! response answers
                             {:id file-id :vern 0 :revn 1 :data (thp/file-data page-id shape-id "Saved" :opacity 0.7)}))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the read settles without compensating the accepted edit"))
         (t/is (= "Saved" (get-in @store path)))
         (t/is (= 0.7 (thp/shape-attr store file-id page-id shape-id :opacity)))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests))))))))

(t/deftest ^:async a-repair-before-a-save-without-an-inverse-reads-the-confirmed-file
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store response answers requests requests$]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             edit     (local-commit file-id {:redo-changes [(thp/rename page-id shape-id "Saved")]})
             answer   (repair-answer 0 :before-edit [(thp/rename page-id shape-id "Repaired")] [])]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saved"))
                    edit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
         (await (thp/answer! response answers answer))
         (await (async/wait-for #(= :get-file (first (peek @requests))) "a missing inverse requires a read"
                                {:signal requests$}))
         (t/is (= "Saved" (thp/shape-name store file-id page-id shape-id)))
         (await (thp/answer! response answers
                             {:id file-id :vern 0 :revn 1 :data (thp/file-data page-id shape-id "From server")}))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the confirmed head settles without replay"))
         (t/is (= "From server" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests))))))))

(defn- ^:async check-contradictory-repair-answer
  [alter-answer]
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             edit     (thp/rename-commit file-id page-id shape-id "Original" "Saved")
             answer   (repair-answer 0 [(thp/rename page-id shape-id "Repaired")] [])]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saved"))
                    edit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
         (await (thp/answer! response answers (alter-answer answer)))
         (await (async/wait-for #(= :get-file (first (peek @requests))) "read the confirmed edit"
                                {:signal requests$}))
         (t/is (:confirmed (get-in @store [:persistence :index (:id @edit)])))
         (t/is (= "Saved" (thp/shape-name store file-id page-id shape-id)))
         (await (thp/answer! response answers
                             {:id file-id :vern 0 :revn 1 :data (thp/file-data page-id shape-id "From server")}))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "settle the confirmed edit"))
         (t/is (= "From server" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [:update-file-v2 :get-file] (mapv first @requests))))))))

(t/deftest ^:async a-repair-id-must-identify-the-confirmed-row
  (await (check-contradictory-repair-answer #(assoc-in % [:repair :id] (uuid/next)))))

(t/deftest ^:async a-repair-revision-must-match-the-confirmed-row
  (await (check-contradictory-repair-answer #(update-in % [:repair :revn] inc))))

(t/deftest ^:async a-repair-position-must-be-known
  (await (check-contradictory-repair-answer #(assoc-in % [:repair :position] :unknown))))

(t/deftest ^:async a-repair-must-carry-a-vector-of-changes
  (await (check-contradictory-repair-answer #(update-in % [:repair :changes] seq))))

(t/deftest ^:async a-file-change-older-than-an-applied-aggregate-does-not-regress-the-view
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             peer     (uuid/next)
             edit-id  (uuid/next)
             msg      {:type :file-change :file-id file-id :vern 0
                       :profile-id (uuid/next) :session-id peer}]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Original")))
         (ptk/emit! store
                    (dwn/handle-file-change
                     (assoc msg :revn 2 :repair-base-revn 0 :repaired true
                            :revision-ids [edit-id (uuid/next)]
                            :changes [(thp/rename page-id shape-id "Repaired")])))
         (await (async/wait-for-store store #(= "Repaired" (thp/shape-name store file-id page-id shape-id))
                                      "the two revisions are applied as one"))
         (ptk/emit! store
                    (dwn/handle-file-change
                     (assoc msg :revn 1 :revision-ids [edit-id]
                            :changes [(thp/rename page-id shape-id "Old")])))
         (await (async/settle))
         (t/is (= "Repaired" (thp/shape-name store file-id page-id shape-id))))))))

(t/deftest ^:async a-repair-waits-for-the-websocket-row-it-actually-depends-on
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response requests requests$ store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             peer     (uuid/next)
             edit     (thp/rename-commit file-id page-id shape-id "Original" "Saving")
             prior    (revision-row file-id 1 peer [(thp/rename page-id shape-id "Peer")])]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saving"))
                    edit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
         (rx/push! response (repair-answer 1
                                           [(thp/rename page-id shape-id "Repaired")] [prior]))
         (await (async/wait-for-store store #(some? (get-in @store [:persistence :index (:id @edit) ::dps/save-result]))
                                      "The answer is awaiting its predecessor"))
         (t/is (= "Saving" (thp/shape-name store file-id page-id shape-id)))
         (ptk/emit! store (dwn/handle-file-change (file-message file-id peer prior)))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "The predecessor makes it safe to apply the repair"))
         (t/is (= "Repaired" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

(t/deftest ^:async a-before-edit-repair-uses-a-peer-predecessor-already-applied-before-the-answer
  (await
   (with-persistence
     (^:async fn [{:keys [file-id session-id response answers requests requests$ store]}]
       (let [page-id (uuid/next)
             shape-id (uuid/next)
             peer (uuid/next)
             child (cts/setup-shape {:id (uuid/next) :type :rect :name "New"
                                     :parent-id uuid/zero :frame-id uuid/zero})
             edit (add-child-commit file-id page-id child)
             prior (revision-row file-id 1 peer [(thp/rename page-id shape-id "Peer")])
             answer (repair-answer 1 :before-edit [(set-root-children page-id [shape-id])] [prior])]
         (open-with-new-child store file-id session-id page-id shape-id child)
         (ptk/emit! store edit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
         (ptk/emit! store (dwn/handle-file-change (file-message file-id peer prior)))
         (await (async/wait-for-store store #(= 1 (get-in @store [:files file-id :revn]))
                                      "the peer is applied before HTTP answers"))
         (await (thp/answer! response answers (assoc-in answer [:recovery :mode] :reload)))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the proven predecessor settles without a read"))
         (t/is (= "Peer" (thp/shape-name store file-id page-id shape-id)))
         (t/is (= [shape-id (:id child)] (root-children store file-id page-id)))
         (t/is (= {1 (:id prior) 2 (get-in answer [:repair :id])}
                  (get-in @store [:persistence :file-order file-id :seen])))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

(t/deftest ^:async a-peer-gap-waits-for-the-save-before-reading-the-file
  (let [save (rx/subject)
        read (rx/subject)]
    (await
     (mock/with-mocks*
       {cf/flags #{}}
       (await
        (with-persistence
          (^:async fn [{:keys [file-id requests requests$ store]}]
            (let [page-id  (uuid/next)
                  shape-id (uuid/next)
                  peer     (uuid/next)
                  edit     (thp/rename-commit file-id page-id shape-id "Original" "Saved")
                  later    (revision-row file-id 2 peer [(thp/rename page-id shape-id "Peer")])
                  answer   (repair-answer 0 :before-edit [(thp/rename page-id shape-id "Repaired")] [])]
              (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saved"))
                         edit ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
              (ptk/emit! store (dwn/handle-file-change (file-message file-id peer later)))
              (await (async/settle))
              (t/is (= [:update-file-v2] (mapv first @requests))
                    "the read could contain the POST, so it must wait for the answer")
              (rx/push! save answer)
              (await (async/wait-for #(= :get-file (first (peek @requests)))
                                     "the confirmed save starts the read for the peer gap" {:signal requests$}))
              (rx/push! read {:id file-id :vern 0 :revn 2 :data (thp/file-data page-id shape-id "Peer")})
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "the read settles the confirmed head"))
              (t/is (= "Peer" (thp/shape-name store file-id page-id shape-id)))
              (t/is (= dps/file-repaired-tag (get-in @store [:notification :tag])))
              (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))
          (fn [cmd _]
            (->> (case cmd :update-file-v2 save :get-file read (rx/empty))
                 (rx/take 1)
                 (rx/observe-on :async)))))))))

(t/deftest ^:async an-opt-in-fallback-keeps-the-edit-over-the-websocket-repair
  (await
   (with-persistence
     (^:async fn [{:keys [file-id session-id response requests requests$ store]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             child    (cts/setup-shape {:id (uuid/next) :type :rect :name "New"
                                        :parent-id uuid/zero :frame-id uuid/zero})
             edit     (add-child-commit file-id page-id child)
             repair   (revision-row file-id 1 repair-session-id [(set-root-children page-id [shape-id])])]
         (open-with-new-child store file-id session-id page-id shape-id child)
         (ptk/emit! store edit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
         (rx/push! response (repair-before-edit-answer repair))
         (await (async/wait-for-store store #(some? (get-in @store [:persistence :index (:id @edit) ::dps/save-result]))
                                      "the fallback awaits the repair"))
         (ptk/emit! store (dwn/handle-file-change (assoc (file-message file-id repair-session-id repair)
                                                         :repaired true)))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the fallback is settled"))
         (t/is (= [shape-id (:id child)] (root-children store file-id page-id)))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

(t/deftest ^:async the-same-revision-number-cannot-stand-in-for-the-required-row
  (let [save (rx/subject)
        read (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (let [page-id  (uuid/next)
               shape-id (uuid/next)
               peer     (uuid/next)
               edit     (thp/rename-commit file-id page-id shape-id "Original" "Saving")
               prior    (revision-row file-id 1 peer [(thp/rename page-id shape-id "Peer")])
               wrong    (assoc prior :id (uuid/next))]
           (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saving"))
                      edit ::dps/force-persist)
           (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
           (ptk/emit! store (dwn/handle-file-change (file-message file-id peer wrong)))
           (rx/push! save (repair-answer 1
                                         [(thp/rename page-id shape-id "Repaired")] [prior]))
           (await (async/wait-for #(some (comp #{:get-file} first) @requests)
                                  "the unrelated row cannot authorize the rebase" {:signal requests$}))
           (t/is (= "Saving" (thp/shape-name store file-id page-id shape-id)))
           (rx/push! read {:id file-id :vern 0 :revn 4
                           :data (thp/file-data page-id shape-id "Newest")})
           (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                        "the server's view settles the save"))
           (t/is (= "Newest" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))
       (fn [cmd _]
         (->> (case cmd :update-file-v2 save :get-file read (rx/empty))
              (rx/observe-on :async)))))))

(t/deftest ^:async a-reconciliation-read-behind-a-newer-observed-change-is-not-installed
  (let [read (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (let [page-id  (uuid/next)
               shape-id (uuid/next)
               peer     (uuid/next)
               row      #(file-message file-id peer (revision-row file-id %1 peer
                                                                  [(thp/rename page-id shape-id %2)]))]
           (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Original"))
                      (dwn/handle-file-change (row 3 "After repair")))
           (await (async/wait-for #(= :get-file (ffirst @requests))
                                  "the gap starts a read" {:signal requests$}))
           (ptk/emit! store
                      (dwn/handle-file-change
                       (assoc (row 2 "Repair") :repair-base-revn 0 :repaired true
                              :revision-ids [(uuid/next) (uuid/next)])))
           (ptk/emit! store (dwn/handle-file-change (row 4 "Most recent")))
           (await (async/wait-for-store store #(= 4 (get-in @store [:persistence :reconciliations file-id :minimum]))
                                        "the read now needs to cover the newer revision"))
           (rx/push! read {:id file-id :vern 0 :revn 3 :data (thp/file-data page-id shape-id "Too old")})
           (await (async/wait-for-store store #(= :persistence-reconciliation-failed
                                                  (get-in @store [:notification :tag]))
                                        "the view is preserved when the read is too old"))
           (t/is (= "Original" (thp/shape-name store file-id page-id shape-id)))
           (t/is (not (dps/terminal-status? (:persistence @store))))
           (t/is (= [:get-file] (mapv first @requests)))))
       (fn [cmd _] (if (= cmd :get-file) (->> read (rx/observe-on :async)) (rx/empty)))))))

(t/deftest ^:async reopening-with-the-same-vern-does-not-install-a-read-from-the-previous-opening
  (let [answer (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (let [page-id (uuid/next)
               shape-id (uuid/next)
               peer (uuid/next)
               initial (assoc (file-message file-id peer
                                            (revision-row file-id 3 peer [(thp/rename page-id shape-id "Peer")]))
                              :repair-base-revn 1 :revision-ids [(uuid/next) (uuid/next)])]
           (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Original"))
                      #(assoc % :workspace-load-id (uuid/next))
                      (dwn/handle-file-change initial))
           (await (async/wait-for #(= :get-file (ffirst @requests))
                                  "the gap launches a read" {:signal requests$}))
           ;; Install the next opening without starting its unrelated shell requests.
           (ptk/emit! store #(-> %
                                 (assoc :workspace-load-id (uuid/next))
                                 (assoc-in [:files file-id] {:id file-id :vern 0 :revn 2
                                                             :data (thp/file-data page-id shape-id "Reopened")})))
           (rx/push! answer {:id file-id :vern 0 :revn 3 :data (thp/file-data page-id shape-id "Old opening")})
           (await (async/settle))
           (t/is (= "Reopened" (thp/shape-name store file-id page-id shape-id)))))
       (fn [cmd _] (if (= cmd :get-file) (->> answer (rx/observe-on :async)) (rx/empty)))))))

(t/deftest ^:async rejecting-the-rest-of-a-repaired-group-keeps-the-saved-prefix
  (let [save (rx/subject)
        read (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store failures]}]
         (let [page-id  (uuid/next)
               shape-id (uuid/next)
               group    (uuid/next)
               edit     (fn [from to]
                          (let [data @(thp/rename-commit file-id page-id shape-id from to)]
                            (ptk/data-event ::dch/commit (assoc data :undo-group group))))
               prefix   (edit "Original" "Saved")
               later    (edit "Saved" "Rejected")]
           (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saved"))
                      prefix ::dps/force-persist)
           (await (async/wait-for #(= 1 (count @requests)) "the prefix is sent" {:signal requests$}))
           (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Rejected"))
                      later ::dps/force-persist)
           (rx/push! save (repair-answer 0
                                         [(thp/rename page-id shape-id "Repaired")] []))
           (await (async/wait-for #(= 2 (count @requests)) "the rest is sent" {:signal requests$}))
           (t/is (= [(:id @prefix)] (mapv :id (get-in @store [:persistence :saved]))))
           (rx/push! save (assoc (thp/rejection (:id @later)) :revn 1))
           (await (async/wait-for #(some (comp #{:get-file} first) @requests)
                                  "the rollback reads instead of undoing the saved prefix" {:signal requests$}))
           (rx/push! read {:id file-id :vern 0 :revn 1 :data (thp/file-data page-id shape-id "Repaired")})
           (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                        "the failed suffix settles against the repaired file"))
           (t/is (= "Repaired" (thp/shape-name store file-id page-id shape-id)))
           (t/is (= 1 (:kept-saved (ex-data (first @failures)))))
           (t/is (= [:update-file-v2 :update-file-v2 :get-file] (mapv first @requests)))))
       (fn [cmd _]
         (->> (case cmd :update-file-v2 save :get-file read (rx/empty))
              (rx/observe-on :async)))))))

(defn- ^:async leave-before-applying-a-repair
  [already-answered?]
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response requests requests$ store failures]}]
       (let [page-id  (uuid/next)
             shape-id (uuid/next)
             group    (uuid/next)
             edit     (fn [from to]
                        (ptk/data-event ::dch/commit
                                        (assoc @(thp/rename-commit file-id page-id shape-id from to)
                                               :undo-group group)))
             prefix   (edit "Original" "Saved")
             later    (edit "Saved" "Rejected")
             prior    (revision-row file-id 1 (uuid/next) [])
             answer   (repair-answer 1
                                     [(thp/rename page-id shape-id "Repaired")] [prior])]
         (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saved"))
                    prefix ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the prefix is sent" {:signal requests$}))
         (ptk/emit! store later ::dps/force-persist)
         (when already-answered?
           (rx/push! response answer)
           (await (async/wait-for-store store
                                        #(get-in @store [:persistence :index (:id @prefix) ::dps/save-result])
                                        "the repair is waiting for a predecessor")))
         (ptk/emit! store #(-> %
                               (dissoc :current-file-id)
                               (update-in [:files file-id] dissoc :data))
                    (ptk/data-event ::dw/finalize-workspace))
         (when-not already-answered?
           (rx/push! response answer))
         (await (async/wait-for #(= 2 (count @requests)) "the prefix settles on exit" {:signal requests$}))
         (rx/push! response (assoc (thp/rejection (:id @later)) :revn 2))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the remaining rejected edit settles without compensation"))
         (t/is (= 1 (:kept-saved (ex-data (first @failures)))))
         (t/is (= [:update-file-v2 :update-file-v2] (mapv first @requests))))))))

(t/deftest ^:async closing-while-a-repair-awaits-a-predecessor-protects-saved-undo
  (await (leave-before-applying-a-repair true)))

(t/deftest ^:async a-repair-answer-for-an-unloaded-file-protects-saved-undo
  (await (leave-before-applying-a-repair false)))

(t/deftest ^:async a-new-vern-releases-a-head-confirmed-during-the-restore
  (let [save (rx/subject)
        read (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (let [other-id (uuid/next)
               page-id  (uuid/next)
               shape-id (uuid/next)
               edit     (thp/rename-commit file-id page-id shape-id "Original" "Saved")
               next     (local-commit other-id)
               restored (thp/file-data page-id shape-id "Restored")]
           (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saved"))
                      #(assoc % :workspace-load-id (uuid/next))
                      edit next ::dps/force-persist)
           (await (async/wait-for #(= 1 (count @requests)) "the original edit is sent" {:signal requests$}))
           ;; The new opening has started, but still holds the old data until
           ;; its file bundle arrives.
           (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
           (rx/push! save (repair-answer 0
                                         [(thp/rename page-id shape-id "Repaired")] []))
           (await (async/wait-for #(some (comp #{:get-file} first) @requests)
                                  "the late save starts a read against the old vern" {:signal requests$}))
           (ptk/emit! store (#'dw/bundle-fetched {:file-id file-id :thumbnails {}
                                                  :file {:id file-id :revn 3 :vern 1 :data restored}}))
           (await (async/wait-for #(= other-id (get-in @requests [2 1 :id]))
                                  "the next file can save without waiting for the obsolete read"
                                  {:signal requests$}))
           (rx/push! read {:id file-id :vern 0 :revn 2 :data (thp/file-data page-id shape-id "Old version")})
           (rx/push! save (thp/save-response 0))
           (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                        "the queue drains after the restore"))
           (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id)))
           (t/is (empty? (get-in @store [:persistence :reconciliations])))
           (t/is (= [:update-file-v2 :get-file :update-file-v2] (mapv first @requests)))))
       (fn [cmd _]
         (->> (case cmd :update-file-v2 save :get-file read (rx/empty))
              (rx/observe-on :async)))))))

;; Scenario: the user adds a child to a page with old damage. The server
;; repairs the page first, storing a repair that sets the root's children
;; without the new child, then stores the user's change, which adds it. The
;; save answer reaches the tab before the repair's message. Proves: the
;; saved commit stays pending until the repair arrives, so the repair goes
;; under it and the tab ends as the server does.
(t/deftest ^:async a-repair-answered-before-its-message-goes-under-the-saved-commit
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [session-id (uuid/next)
             page-id    (uuid/next)
             shape-id   (uuid/next)
             child      (cts/setup-shape {:id (uuid/next) :type :rect :name "Rectangle"
                                          :parent-id uuid/zero :frame-id uuid/zero})
             commit     (add-child-commit file-id page-id child)
             repair     (revision-row file-id 1 repair-session-id [(set-root-children page-id [shape-id])])]
         (open-with-new-child store file-id session-id page-id shape-id child)
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the new child is sent" {:signal requests$}))
         (await (thp/answer! response answers (repair-before-edit-answer repair)))
         (await (async/wait-for-store store #(get-in @store [:persistence :index (:id @commit) ::dps/save-result])
                                      "the saved commit waits for the repair"))
         (t/is (= [(:id @commit)] (vec (get-in @store [:persistence :queue]))))

         (ptk/emit! store (dwn/handle-file-change (assoc (file-message file-id repair-session-id repair) :repaired true)))
         (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                  (empty? (get-in @store [:persistence :queue])))
                                      "the saved commit is acknowledged once the repair arrives"))
         (t/is (= [shape-id (:id child)] (root-children store file-id page-id))
               "the repair goes under the new child, as on the server"))))))

;; Scenario: the repair's message reaches the tab before the save answer.
;; Proves: the answer does not wait for a change the tab already applied.
(t/deftest ^:async a-save-answer-does-not-wait-for-changes-already-received
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [session-id (uuid/next)
             page-id    (uuid/next)
             shape-id   (uuid/next)
             child      (cts/setup-shape {:id (uuid/next) :type :rect :name "Rectangle"
                                          :parent-id uuid/zero :frame-id uuid/zero})
             commit     (add-child-commit file-id page-id child)
             repair     (revision-row file-id 1 repair-session-id [(set-root-children page-id [shape-id])])]
         (open-with-new-child store file-id session-id page-id shape-id child)
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the new child is sent" {:signal requests$}))
         (ptk/emit! store (dwn/handle-file-change (assoc (file-message file-id repair-session-id repair) :repaired true)))
         (await (async/wait-for-store store #(= 1 (get-in @store [:files file-id :revn])) "the repair is applied"))
         (await (thp/answer! response answers (repair-before-edit-answer repair)))
         (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                  (empty? (get-in @store [:persistence :queue])))
                                      "the save lands at once"))
         (t/is (= [shape-id (:id child)] (root-children store file-id page-id)))
         (t/is (= [:update-file-v2] (mapv first @requests))))))))

;; The save names a predecessor whose WebSocket message never arrives.
;; With incremental recovery disabled, the wait expires and a full read
;; settles the confirmed save.
(t/deftest ^:async a-change-that-never-arrives-reloads-the-file
  (let [timeout-s (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id response answers requests requests$ store]}]
         (await
          (mock/with-mocks*
            {cf/flags #{}
             rx/timer (mock/stub (fn [ms]
                                   (if (= ms @#'dps/unseen-changes-timeout-ms)
                                     timeout-s
                                     (rx/subject))))}
            (let [page-id  (uuid/next)
                  shape-id (uuid/next)
                  peer     (uuid/next)
                  commit   (thp/rename-commit file-id page-id shape-id "Original" "Saved")
                  prior    (revision-row file-id 1 peer [(thp/set-attr page-id shape-id :opacity 0.7)])]
              (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Saved"))
                         commit ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))
              (await (thp/answer! response answers
                                  (repair-answer 1 :before-edit [(thp/rename page-id shape-id "Repaired")] [prior])))
              (await (async/wait-for-store store #(get-in @store [:persistence :index (:id @commit) ::dps/save-result])
                                           "the saved commit waits for the peer"))
              (t/is (= [:update-file-v2] (mapv first @requests)))
              (rx/push! timeout-s :tick)
              (await (async/wait-for #(= 2 (count @requests)) "the file reloads" {:signal requests$}))
              (await (thp/answer! response answers {:id file-id :vern 0 :revn 2 :data (thp/file-data page-id shape-id "From server")}))
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "the fresh file settles the save"))
              (t/is (= "From server" (thp/shape-name store file-id page-id shape-id)))
              (t/is (= [:update-file-v2 :get-file] (mapv first @requests)))))))))))

;; Commit boundaries.

(t/deftest ^:async a-save-preserves-commit-boundaries-and-the-order-of-forward-changes
  (await
   (with-persistence
     (^:async fn [{:keys [file-id session-id response answers requests requests$ store]}]
       (let [page-id (uuid/next)
             rename  (fn [name] {:type :mod-page :id page-id :name name})
             commit1 (local-commit file-id {:redo-changes [(rename "B") (rename "C")]
                                            :undo-changes [(rename "B") (rename "A")]})
             commit2 (local-commit file-id {:redo-changes [(rename "D")]
                                            :undo-changes [(rename "C")]})]
         (ptk/emit! store commit1 commit2 ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "both edits go in one save" {:signal requests$}))
         (t/is (= [[:update-file-v2
                    {:id file-id :session-id session-id :revn 0 :vern 0 :features #{}
                     :commits [{:commit-id (:id @commit1)
                                :base-revn 0 :undo-group nil :tags []
                                :changes [(rename "B") (rename "C")]}
                               {:commit-id (:id @commit2)
                                :base-revn 0 :undo-group nil :tags []
                                :changes [(rename "D")]}]}]]
                  @requests))
         (await (thp/answer! response answers (thp/save-response 0)))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the save lands")))))))

;; Scenario: an edit carries the frontend-only :validate-shapes change. The
;; backend stores it and strips it from the peer broadcast; the save must
;; send it as usual. Proves: the save keeps it in the request.
(t/deftest ^:async a-save-keeps-validate-shapes-changes
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [page-id  (uuid/next)
             edit     {:type :mod-page :id page-id :name "Edited"}
             validate {:type :validate-shapes
                       :page-id page-id
                       :shape-ids []
                       :context "test"}
             commit   (ptk/data-event ::dch/commit
                                      {:id (uuid/next)
                                       :file-id file-id
                                       :file-revn 0
                                       :base-revn 0
                                       :file-vern 0
                                       :source :local
                                       :features #{}
                                       :redo-changes [edit validate]
                                       :undo-changes []})]
         (ptk/emit! store commit ::dps/force-persist)
         (await (async/wait-for #(some (comp #{:update-file-v2} first) @requests)
                                "the edit is sent" {:signal requests$}))
         (let [[_ params] (first (filter (comp #{:update-file-v2} first) @requests))]
           (t/is (= [edit validate] (get-in params [:commits 0 :changes]))))
         (await (thp/answer! response answers (thp/save-response 0)))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "the save lands")))))))

;; Scenario: a local edit carries the frontend-only :validate-shapes change
;; and the validation rejects it. Proves: the commit is never emitted, so it
;; is not buffered and nothing reaches the request stream.
(t/deftest ^:async a-locally-rejected-commit-is-not-queued
  (let [errors (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (let [page-id  (uuid/next)
               shape-id (uuid/next)
               ;; The root lists a child that does not exist, so the
               ;; :validate-shapes change reports :child-not-found.
               broken   (-> (thp/file-data page-id shape-id "Original")
                            (assoc :id file-id)
                            (update-in [:pages-index page-id :objects uuid/zero :shapes]
                                       conj (uuid/next)))]
           (ptk/emit! store (thp/open-file file-id page-id broken))
           (ptk/emit! store (dch/commit-changes
                             {:file-id file-id
                              :redo-changes [{:type :mod-page :id page-id :name "Edited"}
                                             {:type :validate-shapes
                                              :page-id page-id
                                              :shape-ids [uuid/zero]
                                              :context "test"}]
                              :undo-changes []}))
           (await (async/settle))
           (t/is (empty? @requests) "the rejected commit is not sent")
           (t/is (not (seq (get-in @store [:persistence :buffer])))
                 "the rejected commit is not buffered")
           (t/is (= :referential-integrity (some-> (first @errors) ex-data :code)))))
       nil
       #(swap! errors conj %)))))

(t/deftest ^:async the-first-transit-save-after-a-wrap-keeps-each-edits-base-and-revision-metadata
  (let [posts       (atom [])
        vern        -2147483648
        loaded-revn 5
        peer-revn   (inc loaded-revn)
        prior-fetch js/fetch
        send-save   (get-method rp/cmd! :default)]
    (try
      (set! js/fetch
            (fn [url params]
              (swap! posts conj [url (.-method ^js params) (transit/decode-str (.-body ^js params))])
              (js/Promise.resolve
               (js/Response. (transit/encode-str (thp/save-response peer-revn vern))
                             #js {:status 200 :headers #js {"content-type" "application/transit+json"}}))))
      (await
       (mock/with-mocks*
         {cf/public-uri (u/uri "https://penpot.example.com")}
         (await
          (with-persistence
            (^:async fn [{:keys [file-id session-id store]}]
              (let [page-id  (uuid/next)
                    shape-id (uuid/next)
                    group-1  (uuid/next)
                    group-2  (uuid/next)
                    rename   #(thp/rename page-id shape-id %)
                    redo-1   [(rename "First edit")]
                    redo-2   [(rename "Second edit")]
                    pending  {:file-id file-id :file-vern 2147483647 :redo-changes [(rename "Old pending edit")]}
                    restored {:id file-id :revn loaded-revn :vern vern
                              :data (thp/file-data page-id shape-id "Restored")}]
                (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Old pending edit"))
                           #(-> %
                                (update-in [:files file-id] assoc :revn (dec loaded-revn) :vern 2147483647)
                                (assoc-in [:persistence :buffer] [pending]))
                           (#'dw/bundle-fetched {:file restored :file-id file-id :thumbnails {}}))
                (await (async/wait-for-store store #(= vern (get-in @store [:files file-id :vern]))
                                             "the full read installs the wrapped version"))
                (t/is (= "Restored" (thp/shape-name store file-id page-id shape-id))
                      "the old pending edit does not replay on the restored base")
                (ptk/emit! store (dch/commit-changes {:redo-changes redo-1
                                                      :undo-changes [(rename "Restored")]
                                                      :undo-group group-1
                                                      :tags #{:position-data}
                                                      :revision-tags #{:derived/tokens :derived/reflow}}))
                (await (async/wait-for-store store #(= "First edit" (thp/shape-name store file-id page-id shape-id))
                                             "the first edit is applied"))
                (let [peer-change (thp/set-attr page-id shape-id :opacity 0.5)]
                  (ptk/emit! store
                             (dwn/handle-file-change
                              {:type :file-change :file-id file-id :revn peer-revn :vern vern
                               :session-id (uuid/next) :profile-id (uuid/next)
                               :revision-ids [(uuid/next)] :changes [peer-change]}))
                  (await (async/wait-for-store store #(and (= peer-revn (get-in @store [:files file-id :revn]))
                                                           (= 0.5 (thp/shape-attr store file-id page-id shape-id :opacity)))
                                               "the peer change is applied")))
                (ptk/emit! store (dch/commit-changes {:redo-changes redo-2
                                                      :undo-changes [(rename "First edit")]
                                                      :undo-group group-2
                                                      :revision-undo-group nil
                                                      :revision-tags #{:derived/text-resize}}))
                (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :buffer])))
                                             "both local edits are buffered"))
                (let [[id-1 id-2] (mapv :id (get-in @store [:persistence :buffer]))]
                  (ptk/emit! store ::dps/force-persist)
                  (await (async/wait-for-store store #(and (seq @posts)
                                                           (= :saved (get-in @store [:persistence :status])))
                                               "the Transit ACK settles the save"))
                  (t/is (= 1 (count @posts)))
                  (t/is (= (inc peer-revn) (get-in @store [:files file-id :revn])))
                  (t/is (empty? (get-in @store [:persistence :queue])))
                  (let [[url method body] (first @posts)]
                    (t/is (= (str "https://penpot.example.com/api/main/methods/update-file-v2?id=" file-id) url))
                    (t/is (= "POST" method))
                    (t/is (= {:id file-id :session-id session-id :revn peer-revn :vern vern}
                             (select-keys body [:id :session-id :revn :vern])))
                    (t/is (= [{:commit-id id-1 :base-revn loaded-revn :undo-group group-1
                               :tags [:derived/reflow :derived/tokens] :changes redo-1}
                              {:commit-id id-2 :base-revn peer-revn :undo-group nil
                               :tags [:derived/text-resize] :changes redo-2}]
                             (:commits body)))))))
            (fn [cmd params]
              (if (= :update-file-v2 cmd)
                (send-save cmd params)
                (rx/empty)))))))
      (finally
        (set! js/fetch prior-fetch)))))

;; Scenario: a save is in flight while a later edit waits in the buffer, and
;; something waits for the edits to be saved (as a library sync does before
;; marking the library synced). The save lands and the queue empties, so the
;; status turns :saved. Proves: the waiter is released only once the
;; buffered edit is saved too.
(t/deftest ^:async waiting-for-the-save-covers-the-buffered-edits
  (await
   (with-persistence
     (^:async fn [{:keys [file-id response answers requests requests$ store]}]
       (let [released? #(dps/terminal-status? (:persistence @store))]
         (ptk/emit! store (local-commit file-id) ::dps/force-persist)
         (await (async/wait-for #(= 1 (count @requests)) "the first edit is sent" {:signal requests$}))
         (ptk/emit! store (local-commit file-id))
         (await (async/wait-for-store store #(seq (get-in @store [:persistence :buffer]))
                                      "the second edit waits in the buffer"))
         (await (thp/answer! response answers (thp/save-response 0)))
         (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                  (empty? (get-in @store [:persistence :queue])))
                                      "the first save lands"))
         (t/is (seq (get-in @store [:persistence :buffer])))
         (t/is (not (released?)) "the buffered edit is not saved yet")
         (ptk/emit! store ::dps/force-persist)
         (await (async/wait-for #(= 2 (count @requests)) "the buffered edit is sent" {:signal requests$}))
         (await (thp/answer! response answers (thp/save-response 1)))
         (await (async/wait-for released? "the waiters are released")))))))

;; Scenario: async work an earlier test left behind reaches the transport
;; stub while this test runs. Proves: the fixture counts only the requests
;; of its own store, so leftovers cannot make the request counts flaky.
(t/deftest ^:async requests-from-outside-the-test-are-not-counted
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests store]}]
       ;; An unqueued commit for this file and a command for an unknown file.
       (rp/cmd! :update-file-v2
                {:id file-id :commits [{:commit-id (uuid/next)}]})
       (rp/cmd! :delete-file-object-thumbnails {:file-id (uuid/next)})
       (t/is (empty? @requests))
       (ptk/emit! store (local-commit file-id) ::dps/force-persist)
       (await (async/wait-for #(= 1 (count @requests)) "the own save is counted"))
       (t/is (= :update-file-v2 (ffirst @requests)))
       (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                    "the own save is confirmed")))
     (fn [_ {:keys [revn]}] (rx/of (thp/save-response revn))))))
