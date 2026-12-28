;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.persistence-retry-test
  "Retry-episode tests for the file persistence save pipeline
  (`app.main.data.persistence`).

  Covers the transient-failure retry contract: transient failures resend
  the head commit with backoff, the budget bounds the episode, guards
  (in-flight, stale token, online resume) prevent double-sends, and hung
  resends across governor windows still earn their own stall report."
  (:require
   [app.common.files.changes :as cpc]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.main.data.changes :as dch]
   [app.main.data.event :as ev]
   [app.main.data.modal :as modal]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.persistence.order :as porder]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.notifications :as dwn]
   [app.main.errors :as errors]
   [app.main.repo :as rp]
   [app.main.router :as rt]
   [app.main.store :as st]
   [app.util.i18n :as i18n]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.i18n :refer [tr-stub]]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.persistence :as thp :refer [local-commit with-persistence]]
   [potok.v2.core :as ptk]))

(defn- instant-backoff
  "Timer double: the backoff delays fire at once and the slow cycle never
  does, so a failure that outlasts the backoff settles in `:error`."
  [ms]
  (if (= ms dps/slow-retry-delay-ms)
    (rx/subject)
    (rx/of :tick)))

(defn- sent-commits
  [requests]
  (into [] (comp (filter #(= :update-file-v2 (first %)))
                 (map (comp :commits second))) @requests))

(defn- save-cursors
  [requests]
  (into [] (keep (fn [[cmd params]]
                   (when (= :update-file-v2 cmd) (:revn params)))) @requests))

(defn- check-failed-save-response
  "Feeds `result` as the transport response and asserts the commit stays
  queued as a failed save instead of being treated as persisted. Retry
  timers fire instantly (stubbed `rx/timer`, slow cycle held), so a
  permanently bad answer exhausts the 3-retry budget and lands terminal: `:error` carrying
  `:invalid-save-response`, queue intact, exactly 4 sends."
  [result]
  (with-persistence
    (^:async fn [{:keys [file-id requests store]}]
      (await
       (mock/with-mocks*
         {rx/timer (mock/stub instant-backoff)}
         (ptk/emit! store (local-commit file-id) ::dps/force-persist)
         (await (async/wait-for-store store #(and (= :error (get-in @store [:persistence :status]))
                                                  (= :invalid-save-response
                                                     (get-in @store [:persistence :error :code]))
                                                  (= 1 (count (get-in @store [:persistence :queue]))))
                                      "invalid response fails the save"))
         (t/is (= :error (get-in @store [:persistence :status])))
         (t/is (= :invalid-save-response (get-in @store [:persistence :error :code])))
         (t/is (= 1 (count (get-in @store [:persistence :queue]))))
         (t/is (= 4 (count @requests)) "initial send plus 3 retries"))))
    (fn [_ _] result)))

;; Variant: an empty answer.
(t/deftest ^:async empty-save-response-preserves-the-queue-as-failed
  (await (check-failed-save-response (rx/empty))))

;; Variant: a nil answer.
(t/deftest ^:async nil-save-response-preserves-the-queue-as-failed
  (await (check-failed-save-response (rx/of nil))))

;; Variant: a negative revision answer.
(t/deftest ^:async invalid-revision-save-response-preserves-the-queue-as-failed
  (await (check-failed-save-response (rx/of {:revn -1}))))

(t/deftest ^:async a-save-acknowledgment-must-match-the-sent-vern
  (await (check-failed-save-response (rx/of (thp/save-response 0 1)))))

(t/deftest ^:async a-save-acknowledgment-must-have-consecutive-written-rows
  (let [answer (assoc-in (thp/save-response 0) [:written 0 :revn] 2)]
    (await (check-failed-save-response (rx/of answer)))))

;; Retry tests.
;;
;; Production contract under test: a transient save failure keeps the head
;; commit queued under `:retrying` and resends it with backoff (2s / 8s /
;; 20s, then terminal). Retry timers are stubbed — instant when the test
;; drives completion, manually fired when it scripts the race — and every
;; stub records its delays so the schedule itself is asserted.
;;
;; Same async pattern as above: triggers stay bare, every assert block is
;; preceded by `wait-for` on its leading signal.

;; Scenario: the first send fails transiently, the retry succeeds. Both
;; sends carry the same commits; the save lands with an empty queue
;; and the episode metadata is cleared. Proves: one transient failure
;; retries the same commit instead of erroring.
(t/deftest ^:async transient-failure-retries-and-saves
  (let [calls (atom 0)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub instant-backoff)}
            (let [page-id (uuid/next)
                  commit  (local-commit file-id {:redo-changes [{:type :mod-page :id page-id :name "Edited"}]
                                                 :undo-changes [{:type :mod-page :id page-id :name "Original"}]})
                  batch   [{:commit-id (:id @commit) :base-revn 0 :undo-group nil :tags []
                            :changes (:redo-changes @commit)}]]
              (ptk/emit! store commit ::dps/force-persist)
              (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                       (empty? (get-in @store [:persistence :queue])))
                                           "retry saves the file"))
              (t/is (= [batch batch] (sent-commits requests))
                    "the retry sends the same ID and forward changes"))
            (t/is (= :saved (get-in @store [:persistence :status])))
            (t/is (empty? (get-in @store [:persistence :queue])))
            (t/is (nil? (get-in @store [:persistence :attempts]))
                  "the episode metadata is cleared on success"))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           (rx/throw (ex-info "offline" {:type :offline}))
           (rx/of (thp/save-response 0))))))))

(t/deftest ^:async a-retry-advances-the-send-cursor-without-changing-the-commits
  (let [backoff (rx/subject)
        calls   (atom 0)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (if (= 2000 ms) backoff (rx/subject))))}
            (let [page-id (uuid/next)
                  shape-id (uuid/next)
                  group   (uuid/next)
                  cause   (uuid/next)
                  rename  #(thp/rename page-id shape-id %)
                  redo-1  [(rename "First edit")]
                  redo-2  [(rename "Second edit")]]
              (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Original"))
                         (dch/commit-changes {:redo-changes redo-1
                                              :undo-changes [(rename "Original")]
                                              :undo-group group
                                              :revision-undo-group cause
                                              :revision-tags #{:derived/reflow}}))
              (await (async/wait-for-store store #(= "First edit" (thp/shape-name store file-id page-id shape-id))
                                           "the first edit is applied"))
              (ptk/emit! store (dch/commit-changes {:redo-changes redo-2
                                                    :undo-changes [(rename "First edit")]
                                                    :undo-group group}))
              (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :buffer])))
                                           "both edits are buffered"))
              (let [[id-1 id-2] (mapv :id (get-in @store [:persistence :buffer]))
                    batch [{:commit-id id-1 :base-revn 0 :undo-group cause
                            :tags [:derived/reflow] :changes redo-1}
                           {:commit-id id-2 :base-revn 0 :undo-group group
                            :tags [] :changes redo-2}]]
                (ptk/emit! store ::dps/force-persist)
                (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                             "the first attempt arms a retry"))
                (ptk/emit! store
                           (dwn/handle-file-change
                            {:type :file-change :file-id file-id :revn 1 :vern 0
                             :session-id (uuid/next) :profile-id (uuid/next)
                             :revision-ids [(uuid/next)]
                             :changes [(thp/set-attr page-id shape-id :opacity 0.5)]}))
                (await (async/wait-for-store store #(= 1 (get-in @store [:files file-id :revn]))
                                             "the peer change rebases the queued edits"))
                (t/is (= "Second edit" (thp/shape-name store file-id page-id shape-id)))
                (t/is (= 0.5 (thp/shape-attr store file-id page-id shape-id :opacity)))
                (rx/push! backoff :tick)
                (await (async/wait-for #(= 2 (count (sent-commits requests))) "the queue resends the edits"
                                       {:signal requests$}))
                (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                             "the ACK for the new cursor settles the queue"))
                (t/is (= [0 1] (mapv (comp :revn second) @requests)))
                (t/is (= [batch batch] (sent-commits requests))))))))
       (fn [cmd {:keys [revn vern]}]
         (case cmd
           :update-file-v2 (if (= 1 (swap! calls inc))
                             (rx/throw (ex-info "rate limited" {:type :rate-limit}))
                             (rx/of (thp/save-response revn vern)))
           (rx/empty)))))))

(defn- file-reads
  [requests]
  (into [] (comp (filter #(= :get-file (first %))) (map second)) @requests))

(t/deftest ^:async a-rejected-retry-releases-the-next-file-after-its-own-read
  (let [first-answer (rx/subject)
        retry-answer (rx/subject)
        next-answer  (rx/subject)
        first-read   (rx/subject)
        next-read    (rx/subject)
        backoff      (rx/subject)
        posts        (atom 0)
        reads        (atom 0)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (if (= 2000 ms) backoff (rx/subject))))}
            (let [library (uuid/next)
                  page    (uuid/next)
                  shape   (uuid/next)
                  asset   (uuid/next)
                  bad     (thp/rename-commit file-id page shape "Original" "Edited")
                  next    (thp/rename-commit library page asset "Saved" "Pending")
                  saved   (thp/rename-commit library page asset "Original" "Saved")
                  ids     #(into [] (comp (filter (comp #{:update-file-v2} first)) (map (comp :id second))) @requests)]
              (ptk/emit! store (thp/open-file-with-library file-id library page
                                                           (thp/file-data page shape "Edited")
                                                           (thp/file-data page asset "Pending"))
                         #(-> %
                              (assoc-in [:files file-id :vern] 0)
                              (assoc-in [:files library :vern] 0)
                              (assoc-in [:persistence :saved] [(assoc @saved :undo-group (:undo-group @bad))]))
                         bad next ::dps/force-persist)
              (await (async/wait-for #(= [file-id] (ids)) "the original attempt is sent" {:signal requests$}))
              (rx/error! first-answer (ex-info "SQL timeout" {:type :server-error :code :statement-timeout}))
              (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                           "the retry is scheduled"))
              (rx/push! backoff :tick)
              (await (async/wait-for #(= [file-id file-id] (ids)) "the retry is sent" {:signal requests$}))
              (rx/push! retry-answer (thp/rejection (:id @bad)))
              (await (async/wait-for #(= #{file-id library} (set (map :id (file-reads requests))))
                                     "both GETs are pending" {:signal requests$}))
              (let [read-for (zipmap (map :id (file-reads requests)) [first-read next-read])]
                (rx/push! (get read-for file-id) {:id file-id :vern 0 :revn 0
                                                  :data (thp/file-data page shape "Original")})
                (await (async/wait-for-store store #(= (:id @next) (peek (get-in @store [:persistence :queue])))
                                             "the library is now the head"))
                (await (async/settle))
                (t/is (= [file-id file-id] (ids)) "the library POST waits for its GET")
                (rx/push! (get read-for library) {:id library :vern 0 :revn 0
                                                  :data (thp/file-data page asset "Saved")}))
              (await (async/wait-for #(= [file-id file-id library] (ids)) "the library save resumes"
                                     {:signal requests$}))
              (rx/push! next-answer (thp/save-response 0))
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "both entries settle"))
              (t/is (= [file-id file-id library] (ids)))
              (t/is (= "Pending" (thp/shape-name store library page asset)))))))
       (fn [cmd _]
         (->> (case cmd
                :update-file-v2 (case (swap! posts inc) 1 first-answer 2 retry-answer 3 next-answer (rx/empty))
                :get-file (if (= 1 (swap! reads inc)) first-read next-read)
                (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(t/deftest ^:async an-unrelated-read-does-not-end-the-heads-active-backoff
  (let [first-answer (rx/subject)
        retry-answer (rx/subject)
        read-answer  (rx/subject)
        backoff      (rx/subject)
        posts        (atom 0)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (if (= 2000 ms) backoff (rx/subject))))}
            (let [library (uuid/next)
                  page    (uuid/next)
                  data    (thp/file-data page (uuid/next) "Library")]
              (ptk/emit! store #(assoc-in % [:files library] {:id library :vern 0 :revn 0 :data data})
                         (local-commit file-id) ::dps/force-persist)
              (await (async/wait-for #(= 1 (count (sent-commits requests))) "the head save is sent"
                                     {:signal requests$}))
              (rx/error! first-answer (ex-info "Connection lost" {:type :gateway-error}))
              (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                           "the head waits for backoff"))
              (let [token (get-in @store [:persistence :retry-token])]
                (ptk/emit! store (#'dps/reconcile-file library {:minimum 0}))
                (await (async/wait-for #(= [library] (mapv :id (file-reads requests)))
                                       "the library read starts" {:signal requests$}))
                (rx/push! read-answer {:id library :vern 0 :revn 1 :data data})
                (await (async/wait-for-store store #(= 1 (get-in @store [:files library :revn]))
                                             "the read installs the library"))
                (await (async/settle))
                (t/is (= 1 @posts) "the read does not bypass backoff")
                (t/is (= token (get-in @store [:persistence :retry-token]))))
              (rx/push! backoff :tick)
              (await (async/wait-for #(= 2 @posts) "the timer starts the retry"))
              (rx/push! retry-answer (thp/save-response 0))
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "the retry settles"))))))
       (fn [cmd _]
         (->> (case cmd
                :update-file-v2 (if (= 1 (swap! posts inc)) first-answer retry-answer)
                :get-file read-answer
                (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(t/deftest ^:async a-slow-recovery-read-is-not-cut-by-the-unseen-changes-timeout
  (let [read-answer (rx/subject)
        timeout     rx/timeout]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page (uuid/next)
               data (thp/file-data page (uuid/next) "Slow")]
           (mock/with-mocks*
             {rx/timeout (mock/stub (fn [ms with ob]
                                      (if (= @#'dps/unseen-changes-timeout-ms ms)
                                        (rx/of nil)
                                        (timeout ms with ob))))}
             (ptk/emit! store
                        #(assoc-in % [:files file-id :data]
                                   (thp/file-data page (uuid/next) "Initial"))
                        (#'dps/reconcile-file file-id {:minimum 0}))
             (await (async/wait-for #(= [file-id] (mapv :id (file-reads requests)))
                                    "the recovery read starts" {:signal requests$}))
             (await (async/settle))
             (t/is (= 0 (get-in @store [:files file-id :revn]))
                   "the read stays pending instead of timing out")
             (rx/push! read-answer {:id file-id :vern 0 :revn 1 :data data})
             (await (async/wait-for-store store #(= 1 (get-in @store [:files file-id :revn]))
                                          "the delayed read installs the state")))))
       (fn [cmd _]
         (->> (case cmd :get-file read-answer (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(t/deftest ^:async a-workspace-replacing-read-error-drops-the-file-commits
  (let [cause    (ex-info "gone" {:type :not-found})
        read     (rx/subject)
        captured (atom nil)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page (uuid/next)]
           (ptk/emit! store
                      #(assoc-in % [:files file-id :data]
                                 (thp/file-data page (uuid/next) "Initial"))
                      (#'dps/reconcile-file file-id {:minimum 0})
                      (thp/rename-commit file-id page (uuid/next) "A" "B")
                      ::dps/force-persist)
           (await (async/wait-for #(= 1 (count (file-reads requests)))
                                  "the recovery read starts before the save can be sent" {:signal requests$}))
           (await (async/wait-for-store store #(seq (get-in @store [:persistence :queue]))
                                        "the local edit is queued"))
           (t/is (empty? (sent-commits requests)))
           (rx/error! read cause)
           (await (async/wait-for-store store
                                        #(nil? (get-in @store [:persistence :reconciliations file-id]))
                                        "the reconciliation is abandoned"))
           (t/is (= :not-found (:type (ex-data @captured))))
           (t/is (empty? (get-in @store [:persistence :queue])))))
       (fn [cmd _]
         (case cmd
           :get-file read
           :update-file-v2 (rx/empty)
           (rx/empty)))
       #(reset! captured %)))))

(t/deftest ^:async a-non-replacing-read-error-keeps-the-file-commits
  (let [cause    (ex-info "forbidden" {:type :authorization})
        read     (rx/subject)
        captured (atom nil)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page (uuid/next)]
           (ptk/emit! store
                      #(assoc-in % [:files file-id :data]
                                 (thp/file-data page (uuid/next) "Initial"))
                      (#'dps/reconcile-file file-id {:minimum 0})
                      (thp/rename-commit file-id page (uuid/next) "A" "B")
                      ::dps/force-persist)
           (await (async/wait-for #(= 1 (count (file-reads requests)))
                                  "the recovery read starts before the save can be sent" {:signal requests$}))
           (await (async/wait-for-store store #(seq (get-in @store [:persistence :queue]))
                                        "the local edit is queued"))
           (t/is (empty? (sent-commits requests)))
           (rx/error! read cause)
           (await (async/wait-for-store store
                                        #(nil? (get-in @store [:persistence :reconciliations file-id]))
                                        "the reconciliation is abandoned"))
           (await (async/settle))
           (t/is (= :authorization (:type (ex-data @captured))))
           (t/is (seq (get-in @store [:persistence :queue])))
           (t/is (= :error (get-in @store [:persistence :status])))))
       (fn [cmd _]
         (case cmd
           :get-file read
           (rx/empty)))
       #(reset! captured %)))))

(defn- reconciliation-notices
  [store]
  (filterv #(= :persistence-reconciliation-failed (:tag %))
           (ntf/get-notifications @store)))

(defn- click-reconciliation-retry
  [store]
  (let [retry (-> (reconciliation-notices store) first :links first :callback)]
    (with-redefs [st/emit! (fn
                             ([event] (ptk/emit! store event))
                             ([event & events] (apply ptk/emit! store event events)))]
      (retry))))

(defn- ^:async retry-followed-by-terminal-read
  [library]
  (let [terminal      (rx/subject)
        cause         (ex-info "Forbidden" {:type :authorization})
        transient     (ex-info "Unavailable" {:type :service-unavailable})
        read-counts   (atom {})
        captured      (atom nil)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (let [page         (uuid/next)
               data         (thp/file-data page (uuid/next) "Initial")
               get-file-ids #(mapv :id (file-reads requests))
               post-count   #(count (sent-commits requests))]
           (ptk/emit! store
                      #(cond-> (-> %
                                   (assoc :route {:data {:name :workspace}}
                                          :workspace-load-id :opening)
                                   (assoc-in [:files file-id :data] data))
                         library (assoc-in [:files library] {:id library :vern 0 :revn 0
                                                             :library-of file-id :name "Library"
                                                             :data data}))
                      (#'dps/reconcile-file file-id {:minimum 0})
                      (local-commit file-id)
                      ::dps/force-persist)
           (await (async/wait-for-store store #(seq (reconciliation-notices store))
                                        "the failed read offers Retry"))
           (await (async/wait-for-store store #(seq (get-in @store [:persistence :queue]))
                                        "the edit remains queued"))
           (click-reconciliation-retry store)
           (await (async/wait-for #(= [file-id file-id] (get-file-ids))
                                  "Retry sends another read" {:signal requests$}))
           (when library
             (ptk/emit! store (#'dps/reconcile-file library {:minimum 0}))
             (await (async/wait-for-store store
                                          #(false? (get-in @store [:persistence :reconciliations library :loading]))
                                          "the library read also fails transiently")))
           (let [queue (get-in @store [:persistence :queue])
                 reads (get-file-ids)
                 posts (post-count)]
             (rx/error! terminal cause)
             (await (async/wait-for #(identical? cause @captured)
                                    "the terminal cause reaches the store error handler"))
             (await (async/settle))
             (t/is (= :error (get-in @store [:persistence :status])))
             (t/is (= queue (get-in @store [:persistence :queue])))
             (t/is (nil? (get-in @store [:persistence :reconciliations file-id])))
             (t/is (= reads (get-file-ids)) "refreshing the notice must not read")
             (t/is (= posts (post-count)) "refreshing the notice must not save")
             (if library
               (do
                 (t/is (= 1 (count (reconciliation-notices store))))
                 (click-reconciliation-retry store)
                 (await (async/wait-for #(= (conj reads library) (get-file-ids))
                                        "the remaining Retry only reads the library" {:signal requests$}))
                 (t/is (= posts (post-count))))
               (t/is (empty? (reconciliation-notices store))
                     "the final terminal read removes the obsolete Retry")))))
       (fn [cmd {:keys [id]}]
         (if (= :get-file cmd)
           (let [attempt (get (swap! read-counts update id (fnil inc 0)) id)]
             (cond
               (= attempt 1) (rx/throw transient)
               (= id library) (rx/subject)
               :else terminal))
           (rx/empty)))
       #(reset! captured %)))))

(t/deftest ^:async a-terminal-retry-removes-the-last-reconciliation-notice
  (await (retry-followed-by-terminal-read nil)))

(t/deftest ^:async a-terminal-retry-keeps-the-unrelated-library-retry
  (await (retry-followed-by-terminal-read (uuid/next))))

(t/deftest ^:async a-reconciliation-notice-names-and-retries-every-failed-file
  (let [other (uuid/next)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (let [page       (uuid/next)
               other-page (uuid/next)]
           ;; The notice runs at emit time, so the stub must wrap the emit.
           (with-redefs [i18n/tr tr-stub]
             (ptk/emit! store
                        #(-> %
                             (assoc-in [:files file-id :data]
                                       (thp/file-data page (uuid/next) "Current"))
                             (assoc-in [:files file-id :name] "Current")
                             (assoc-in [:files other :data]
                                       (thp/file-data other-page (uuid/next) "Other"))
                             (assoc-in [:files other :name] "Other")
                             (assoc-in [:persistence :reconciliations file-id]
                                       {:loading false :minimum 0 :vern 0})
                             (assoc-in [:persistence :reconciliations other]
                                       {:loading false :minimum 0 :vern 0}))
                        (#'dps/refresh-reconciliation-notice)))
           (await (async/wait-for-store store #(some? (get-in @store [:notification :links]))
                                        "the notice is shown"))
           (t/is (= "errors.save-reconciliation-failed-in-file(Other)"
                    (get-in @store [:notification :content])))
           (let [callback (-> @store :notification :links first :callback)]
             ;; The link emits through `st/emit!`, which targets the global
             ;; store; route it to the fixture's store instead.
             (with-redefs [st/emit! (fn
                                      ([event] (ptk/emit! store event))
                                      ([event & events] (apply ptk/emit! store event events)))]
               (callback))
             (await (async/wait-for #(= 2 (count (filter (comp #{:get-file} first)
                                                         @requests)))
                                    "both files are retried" {:signal requests$})))))
       (fn [_ _] (rx/empty))))))

(defn- library-save-state
  "State where `library` is the linked, confirmed head of an open file and
  its post-save read is pending for `entry`."
  [file-id library entry page]
  #(-> %
       (assoc-in [:files file-id :data] (thp/file-data page (uuid/next) "Current"))
       (assoc-in [:files library] {:id library :revn 0 :vern 0
                                   :library-of file-id
                                   :data (thp/file-data page (uuid/next) "Library")})
       (assoc-in [:persistence :index entry] {:id entry :file-id library
                                              :file-vern 0 :confirmed true})
       (update-in [:persistence :queue] conj entry)
       (assoc-in [:persistence :reconciliations library]
                 {:loading false :library-consumer file-id
                  :entry-id entry :vern 0})))

(t/deftest ^:async a-library-read-with-a-typed-error-settles-without-error
  (let [library (uuid/next)
        entry   (uuid/next)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (ptk/emit! store
                    (library-save-state file-id library entry (uuid/next))
                    (#'dps/reconcile-file library {:minimum 0 :retry true}))
         (await (async/wait-for #(= [library] (mapv :id (file-reads requests)))
                                "the library read starts" {:signal requests$}))
         (await (async/wait-for-store store
                                      #(nil? (get-in @store [:persistence :reconciliations library]))
                                      "the typed error settles the reconciliation"))
         (await (async/settle))
         ;; The save is acknowledged instead of halting the queue.
         (t/is (true? (get-in @store [:persistence :index entry ::dps/acknowledged])))
         (t/is (not= :error (get-in @store [:persistence :status]))))
       (fn [cmd _]
         (case cmd
           :get-file (rx/throw (ex-info "gone" {:type :not-found}))
           (rx/empty)))))))

(t/deftest ^:async a-library-read-without-a-type-keeps-the-retry
  (let [library (uuid/next)
        entry   (uuid/next)]
    (await
     (thp/with-persistence
       (^:async fn [{:keys [file-id store requests requests$]}]
         (ptk/emit! store
                    (library-save-state file-id library entry (uuid/next))
                    (#'dps/reconcile-file library {:minimum 0 :retry true}))
         (await (async/wait-for #(= [library] (mapv :id (file-reads requests)))
                                "the library read starts" {:signal requests$}))
         (await (async/wait-for-store store
                                      #(and (some? (get-in @store [:persistence :reconciliations library]))
                                            (false? (get-in @store [:persistence :reconciliations library :loading])))
                                      "the read stops loading"))
         (await (async/settle))
         ;; An untyped failure is not terminal: the read stays retryable.
         (t/is (fn? (-> @store :notification :links first :callback)))
         (t/is (not= :error (get-in @store [:persistence :status]))))
       (fn [cmd _]
         (case cmd
           :get-file (rx/throw (ex-info "offline" {}))
           (rx/empty)))))))

(defn- ^:async check-head-read-and-backoff
  [first]
  (let [first-answer  (rx/subject)
        retry-answer  (rx/subject)
        first-read    (rx/subject)
        next-read     (rx/subject)
        backoff       (rx/subject)
        posts         (atom 0)
        reads         (atom 0)
        timers        (atom [])
        notice-first? (contains? #{:notice :instant-backoff} first)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms]
                                   (swap! timers conj ms)
                                   (cond
                                     (not= 2000 ms) (rx/subject)
                                     (= :instant-backoff first) (rx/of :tick)
                                     :else backoff)))}
            (let [page    (uuid/next)
                  shape   (uuid/next)
                  edit    (thp/rename-commit file-id page shape "Original" "Local")
                  remote  {:type :file-change :file-id file-id :profile-id (uuid/next)
                           :session-id (uuid/next) :vern 0 :revn 2
                           :revision-ids [(uuid/next)] :changes [(thp/rename page shape "Peer")]}
                  file    {:id file-id :vern 0 :revn 2 :data (thp/file-data page shape "Peer")}
                  sent    #(count (sent-commits requests))]
              (ptk/emit! store (thp/open-file file-id page (thp/file-data page shape "Local"))
                         #(-> %
                              (assoc-in [:files file-id :vern] 0)
                              (assoc-in [:persistence :file-order file-id] (porder/loaded 0 0)))
                         edit ::dps/force-persist)
              (await (async/wait-for #(= 1 (sent)) "the first save is sent" {:signal requests$}))
              (when notice-first?
                (ptk/emit! store (dwn/handle-file-change remote))
                (await (async/settle))
                (t/is (empty? (file-reads requests)) "the gap waits for the in-flight POST"))
              (rx/error! first-answer (ex-info "Rate limited before writing" {:type :rate-limit}))
              (await (async/wait-for #(some #{2000} @timers) "the retry timer is armed"))
              (when-not notice-first?
                (ptk/emit! store (dwn/handle-file-change remote)))
              (await (async/wait-for #(= [file-id] (mapv :id (file-reads requests)))
                                     "a revision gap starts a read of the head's file" {:signal requests$}))
              (when (not= :read first)
                (when (not= :instant-backoff first)
                  (rx/push! backoff :tick))
                (await (async/settle))
                (t/is (= 1 (sent)) "the expired timer cannot send before the read"))
              (when (= :failed-read first)
                (do
                  (rx/push! first-read nil)
                  (await (async/wait-for-store store
                                               #(false? (get-in @store [:persistence :reconciliations file-id :loading]))
                                               "the failed read stays pending"))
                  (t/is (= 1 (sent)))
                  (ptk/emit! store (#'dps/reconcile-file file-id {:retry true}))
                  (await (async/wait-for #(= 2 (count (file-reads requests)))
                                         "the read is retried" {:signal requests$}))))
              (if (= :replaced first)
                (do
                  (ptk/emit! store (#'dw/bundle-fetched
                                    {:file-id file-id :thumbnails {}
                                     :file (assoc file :vern 1 :data (thp/file-data page shape "Restored"))}))
                  (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                               "the restored version retires the old queue entry"))
                  (rx/push! first-read file)
                  (await (async/settle))
                  (t/is (= 1 (sent)) "a read of the replaced version cannot send the retry")
                  (t/is (= "Restored" (thp/shape-name store file-id page shape))))
                (do
                  (rx/push! (if (= :failed-read first) next-read first-read) file)
                  (await (async/wait-for-store store #(= 2 (get-in @store [:files file-id :revn]))
                                               "the read installs the live base"))
                  (when (= :read first)
                    (await (async/settle))
                    (t/is (= 1 (sent)) "the completed read cannot bypass an active backoff")
                    (rx/push! backoff :tick))
                  (await (async/wait-for #(= 2 (sent)) "exactly one retry is sent" {:signal requests$}))
                  (t/is (apply = (sent-commits requests)) "the retry preserves the commits and their IDs")
                  (t/is (= [0 2] (save-cursors requests)) "the retry sends from the installed base")
                  (t/is (= [2000] @timers) "the read does not restart the backoff budget")
                  (t/is (= 1 (get-in @store [:persistence :attempts])))
                  (t/is (seq (get-in @store [:persistence :queue])) "the GET did not acknowledge the edit")
                  (rx/push! retry-answer (thp/save-response 2))
                  (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                               "the retry settles"))
                  (t/is (= (if (= :failed-read first) 2 1) (count (file-reads requests)))
                        "the confirmed retry needs no new read")
                  (t/is (= 3 (get-in @store [:files file-id :revn])))
                  (t/is (= 2 (sent)))
                  (t/is (= "Local" (thp/shape-name store file-id page shape)))))))))
       (fn [cmd _]
         (->> (case cmd
                :update-file-v2 (if (= 1 (swap! posts inc)) first-answer retry-answer)
                :get-file (if (= 1 (swap! reads inc)) first-read next-read)
                (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(t/deftest ^:async an-expired-retry-resumes-after-a-read-of-its-own-file
  (await (check-head-read-and-backoff :timer)))

(t/deftest ^:async a-read-of-the-head-does-not-bypass-an-active-backoff
  (await (check-head-read-and-backoff :read)))

(t/deftest ^:async a-failed-read-does-not-consume-the-expired-retry
  (await (check-head-read-and-backoff :failed-read)))

(t/deftest ^:async replacing-the-heads-version-retires-its-expired-retry
  (await (check-head-read-and-backoff :replaced)))

(t/deftest ^:async admission-rejection-releases-an-already-deferred-gap-read
  (await (check-head-read-and-backoff :notice)))

(t/deftest ^:async a-retry-expiring-before-read-admission-waits-for-the-deferred-gap-read
  (await (check-head-read-and-backoff :instant-backoff)))

(t/deftest ^:async admission-rejection-releases-an-already-deferred-restore-read
  (let [save    (rx/subject)
        read    (rx/subject)
        reread  (rx/subject)
        backoff (rx/subject)
        gets    (atom 0)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (if (= 2000 ms) backoff (rx/subject))))}
            (let [page       (uuid/next)
                  shape      (uuid/next)
                  load-id    (uuid/next)
                  edit       (thp/rename-commit file-id page shape "Original" "Local")
                  restored   {:id file-id :vern -1 :revn 3 :data (thp/file-data page shape "Restored")}
                  read-ids   #(mapv :id (file-reads requests))
                  settled    (atom [])
                  sub        (->> (ptk/input-stream store)
                                  (rx/filter (ptk/type? ::dps/commit-persisted))
                                  (rx/subs! #(swap! settled conj (:id @%))))]
              (try
                (ptk/emit! store
                           #(assoc % :workspace-load-id load-id)
                           (thp/open-file file-id page (thp/file-data page shape "Local"))
                           edit ::dps/force-persist)
                (await (async/wait-for #(= 1 (count (sent-commits requests))) "the first POST is sent"
                                       {:signal requests$}))
                (ptk/emit! store (dwn/handle-file-restored {:type :file-restored :file-id file-id
                                                            :revn 3 :vern -1 :label "Snapshot"}))
                (await (async/settle))
                (t/is (empty? (read-ids)) "the restore waits for the in-flight POST")
                (rx/error! save (ex-info "Rate limited before writing" {:type :rate-limit}))
                (await (async/wait-for #(= [file-id] (read-ids)) "the 429 releases the restore read"
                                       {:signal requests$}))
                (t/is (= 1 (get-in @store [:persistence :attempts])) "the failure is classified before the GET")
                (rx/push! backoff :tick)
                (await (async/settle))
                (t/is (= [0] (save-cursors requests)) "the expired timer does not resend")

                ;; A snapshot of the announced version below its floor is not enough.
                (rx/push! read (assoc restored :revn 2))
                (await (async/wait-for #(= [file-id file-id] (read-ids)) "the read below the restore floor is retried"
                                       {:signal requests$}))
                (t/is (= 0 (get-in @store [:files file-id :vern])))
                (t/is (= "Local" (thp/shape-name store file-id page shape)))
                (rx/push! reread restored)
                (await (async/wait-for-store store #(and (= -1 (get-in @store [:files file-id :vern]))
                                                         (= :saved (get-in @store [:persistence :status])))
                                             "the new version installs and retires the retry"))
                (t/is (= 3 (get-in @store [:files file-id :revn])))
                (t/is (= "Restored" (thp/shape-name store file-id page shape)))
                (t/is (= {:label "Snapshot" :unsaved true}
                         (select-keys (get-in @store [::modal/modal :props]) [:label :unsaved])))
                (t/is (empty? (get-in @store [:persistence :queue])))
                (t/is (empty? @settled) "the replaced edit was never acknowledged")
                (t/is (= [0] (save-cursors requests)) "no POST targets the replaced version")
                (finally (rx/dispose! sub)))))))
       (fn [cmd _]
         (->> (case cmd
                :update-file-v2 save
                :get-file (if (= 1 (swap! gets inc)) read reread)
                (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(t/deftest ^:async an-uncertain-save-does-not-replay-over-a-peer-gap-before-confirmation
  (let [save    (vec (repeatedly 3 rx/subject))
        read    (rx/subject)
        backoff {2000 (rx/subject) 8000 (rx/subject)}
        timers  (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (swap! timers conj ms) (get backoff ms (rx/subject))))}
            (let [page  (uuid/next)
                  shape (uuid/next)
                  edit  (thp/rename-commit file-id page shape "Original" "Local")
                  peer  {:type :file-change :file-id file-id :profile-id (uuid/next)
                         :session-id (uuid/next) :vern 0 :revn 2
                         :revision-ids [(uuid/next)] :changes [(thp/rename page shape "Peer")]}]
              (ptk/emit! store (thp/open-file file-id page (thp/file-data page shape "Local"))
                         edit ::dps/force-persist)
              (await (async/wait-for #(= 1 (count (sent-commits requests))) "the first save is sent"
                                     {:signal requests$}))
              (rx/error! (first save) (ex-info "Gateway timeout" {:type :gateway-error}))
              (await (async/wait-for #(= [2000] @timers) "the ordinary retry is scheduled"))
              (ptk/emit! store (dwn/handle-file-change peer))
              (await (async/settle))
              (t/is (empty? (file-reads requests)) "a read cannot disambiguate the first write")
              (rx/push! (get backoff 2000) :tick)
              (await (async/wait-for #(= 2 (count (sent-commits requests))) "the existing retry can send"
                                     {:signal requests$}))
              (rx/error! (second save) (ex-info "Rate limited before writing" {:type :rate-limit}))
              (await (async/wait-for #(= [2000 8000] @timers) "the 429 consumes the next backoff"))
              (await (async/settle))
              (t/is (empty? (file-reads requests)) "the 429 proves nothing about the first POST")
              (rx/push! (get backoff 8000) :tick)
              (await (async/wait-for #(= 3 (count (sent-commits requests))) "the deferred read does not block the retry"
                                     {:signal requests$}))
              (t/is (apply = (sent-commits requests)) "the retry preserves the edit identity")
              (rx/push! (nth save 2) (thp/save-response 2))
              (await (async/wait-for #(= 1 (count (file-reads requests))) "only the ACK releases the read"
                                     {:signal requests$}))
              (t/is (seq (get-in @store [:persistence :queue])) "the acknowledged retry still waits for the GET")
              (rx/push! read {:id file-id :vern 0 :revn 4
                              :data (thp/file-data page shape "Later peer edit")})
              (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                           "the retry settles without resending the edit"))
              (t/is (= "Later peer edit" (thp/shape-name store file-id page shape)))
              (t/is (= 3 (count (sent-commits requests))))))))
       (let [posts (atom 0)]
         (fn [cmd _]
           (->> (case cmd
                  :update-file-v2 (nth save (dec (swap! posts inc)))
                  :get-file read
                  (rx/empty))
                (rx/take 1)
                (rx/observe-on :async))))))))

(t/deftest ^:async restoring-a-library-releases-a-retry-that-already-sent
  (let [answers (repeatedly 3 rx/subject)
        read    (rx/subject)
        backoff (rx/subject)
        posts   (atom 0)
        timers  (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms]
                                   (swap! timers conj ms)
                                   (if (= 2000 ms) backoff (rx/subject))))}
            (let [team      (uuid/next)
                  library   (uuid/next)
                  load-id   (uuid/next)
                  page      (uuid/next)
                  shape     (uuid/next)
                  post-ids  #(into [] (keep (fn [[cmd params]]
                                              (when (= cmd :update-file-v2) (:id params)))) @requests)
                  settled   (atom [])
                  sub       (->> (ptk/input-stream store)
                                 (rx/filter (ptk/type? ::dps/commit-persisted))
                                 (rx/subs! #(swap! settled conj (:file-id @%))))]
              (try
                (ptk/emit! store
                           #(-> %
                                (assoc :current-team-id team :workspace-load-id load-id)
                                (assoc-in [:files library]
                                          {:id library :library-of file-id :library-link-id [load-id library]
                                           :vern 0 :revn 0 :data (thp/file-data page shape "Local")}))
                           (thp/rename-commit library page shape "Original" "Local")
                           ::dps/force-persist)
                (await (async/wait-for #(= [library] (post-ids)) "the first library POST starts"
                                       {:signal requests$}))
                (rx/error! (first answers) (ex-info "Gateway timeout" {:type :gateway-error}))
                (await (async/wait-for #(= [2000] @timers) "the retry timer is armed"))
                (rx/push! backoff :tick)
                (await (async/wait-for #(= [library library] (post-ids)) "the retry POST starts"
                                       {:signal requests$}))
                (ptk/emit! store (local-commit file-id) ::dps/force-persist
                           (dwn/handle-library-restored
                            {:topic team :file-id library :revn 1 :vern 1}))
                (await (async/settle))
                (t/is (empty? (file-reads requests)) "the restore waits for the retry POST")
                (rx/error! (second answers) (ex-info "Version conflict" {:type :validation :code :vern-conflict}))
                (await (async/wait-for #(= [library] (mapv :id (file-reads requests)))
                                       "the failed attempt releases the restore read" {:signal requests$}))
                (rx/push! read {:id library :revn 1 :vern 1 :data (thp/file-data page shape "Restored")})
                (await (async/wait-for #(= [library library file-id] (post-ids))
                                       "the next file saves without another library POST" {:signal requests$}))
                (rx/push! (nth answers 2) (thp/save-response 0))
                (await (async/wait-for-store store #(dps/terminal-status? (:persistence @store))
                                             "the persistence queue drains"))
                (t/is (= [file-id] @settled) "the conflicted attempt is not a confirmed save")
                (let [notice (some #(when (= :persistence-library-save-rejected (:tag %)) %)
                                   (ntf/get-notifications @store))]
                  (t/is (pos-int? (:timeout notice)) "the rejected library POST shows a timed notice")
                  (t/is (= [2000 (:timeout notice)] @timers) "only the toast timer follows the first backoff"))
                (t/is (= "Restored" (thp/shape-name store library page shape)))
                (finally (rx/dispose! sub)))))))
       (fn [cmd _]
         (->> (case cmd
                :update-file-v2 (nth answers (dec (swap! posts inc)))
                :get-file read
                (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(defn- ^:async check-same-version-read-after-save-failure
  [scenario]
  (let [saves   (vec (repeatedly 4 rx/subject))
        reads   (vec (repeatedly 2 rx/subject))
        backoff {2000 (rx/subject) 8000 (rx/subject)}
        posts   (atom 0)
        gets    (atom 0)
        timers  (atom [])
        retry?  (contains? #{:retry :relink-get-first :relink-backoff-first :relink-retry-replaced} scenario)
        replaced? (contains? #{:relink-terminal-replaced :relink-retry-replaced} scenario)
        relink-before? (or replaced? (contains? #{:relink-terminal :relink-get-first :relink-backoff-first} scenario))
        limited (ex-info "Rate limited before writing" {:type :rate-limit})]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store failures]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms]
                                   (swap! timers conj ms)
                                   (get backoff ms (rx/subject))))}
            (let [team     (uuid/next)
                  load-id  (uuid/next)
                  library  (uuid/next)
                  link-id  [load-id (uuid/next)]
                  next-link [load-id (uuid/next)]
                  page     (uuid/next)
                  shape    (uuid/next)
                  scope    {:library-consumer file-id :load-id load-id :library-link-id link-id}
                  version  (fn [revn name]
                             {:id library :revn revn :vern 1 :data (thp/file-data page shape name)})
                  register #(dwl/libraries-fetched file-id load-id [{:id library :library-link-id %}] {})
                  notice   #(dwn/handle-library-restored {:topic team :file-id library :revn % :vern 1})
                  delta    (dwn/handle-library-change
                            {:type :library-change :profile-id (uuid/next) :file-id library
                             :session-id (uuid/next) :revn 3 :modified-at (ct/now)
                             :changes [(thp/rename page shape "Peer")]})
                  params   #(mapv second (filter (comp #{:update-file-v2} first) @requests))
                  post-ids #(mapv :id (params))
                  path     [:persistence :reconciliations library]
                  settled  (atom [])
                  sub      (->> (ptk/input-stream store)
                                (rx/filter (ptk/type? ::dps/commit-persisted))
                                (rx/subs! #(swap! settled conj (:file-id @%))))]
              (try
                (ptk/emit! store #(assoc % :workspace-load-id load-id :current-team-id team)
                           (register link-id) delta
                           (dps/linked-library-loaded scope (version 2 "Original")))
                (t/is (empty? (file-reads requests)) "the early delta does not start a read")
                (ptk/emit! store
                           (dch/commit-changes {:file-id library
                                                :undo-group (uuid/next)
                                                :redo-changes [(thp/rename page shape "Local")]
                                                :undo-changes [(thp/rename page shape "Original")]})
                           ::dps/force-persist)
                (await (async/wait-for #(= [library] (post-ids)) "the first library POST starts"
                                       {:signal requests$}))
                (when retry?
                  (rx/error! (first saves) limited)
                  (await (async/wait-for #(= [2000] @timers) "the first retry is scheduled"))
                  (rx/push! (get backoff 2000) :tick)
                  (await (async/wait-for #(= [library library] (post-ids)) "the first retry sends"
                                         {:signal requests$})))
                (when relink-before?
                  (ptk/emit! store
                             (dwl/cleanup-unlinked-libraries file-id load-id {library link-id} {} [])
                             (register next-link) delta
                             (dps/linked-library-loaded (assoc scope :library-link-id next-link) (version 2 "Relinked"))))
                (ptk/emit! store (local-commit file-id) ::dps/force-persist
                           (if replaced?
                             (dwn/handle-library-restored {:topic team :file-id library :revn 3 :vern 2})
                             (notice 2)))
                (t/is (empty? (file-reads requests)) "the restore waits for the in-flight save")
                (rx/error! (get saves (if retry? 1 0))
                           (if retry? limited
                               (ex-info "Invalid changes" {:type :validation :code :params-validation})))
                (await (async/wait-for #(= [library] (mapv :id (file-reads requests))) "the failed POST releases the read"
                                       {:signal requests$}))
                (t/is (= "no-store" (::rp/cache (meta (first (file-reads requests))))))
                (when relink-before?
                  (t/is (= next-link (:library-link-id (get-in @store path))) "the new link owns the GET")
                  (if retry?
                    (t/is (= [2000 8000] @timers) "the old-link failure is classified before the GET finishes")
                    (t/is (= :params-validation (get-in @store [:persistence :error :code]))
                          "the new link does not defer classification of a terminal failure"))
                  (t/is (empty? @settled))
                  (t/is (= [library] (distinct (post-ids))) "no other file sends before the old failure is handled"))
                (case scenario
                  (:retry :relink-get-first :relink-backoff-first)
                  (do
                    (when (= :relink-backoff-first scenario)
                      (rx/push! (get backoff 8000) :tick)
                      (await (async/settle))
                      (t/is (= [library library] (post-ids)) "an expired backoff waits for the new link's read"))
                    (rx/push! (first reads) (version 3 "Peer"))
                    (await (async/wait-for-store store #(= 3 (get-in @store [:files library :revn]))
                                                 "the observed revision installs without changing version"))
                    (await (async/settle))
                    (t/is (empty? @settled) "the read does not acknowledge the failed POST")
                    (t/is (= [2000 8000] @timers) "the next backoff does not restart the episode")
                    (when (= [2000 8000] @timers)
                      (when-not (= :relink-backoff-first scenario)
                        (t/is (= [library library] (post-ids)) "a retry is not sent before the backoff")
                        (rx/push! (get backoff 8000) :tick))
                      (await (async/wait-for #(= [library library library] (post-ids)) "the second retry sends"
                                             {:signal requests$}))
                      (t/is (apply = (sent-commits requests)) "retry preserves IDs, groups, base and changes")
                      (t/is (= [2 2 3] (mapv :revn (params))))
                      (let [{:keys [revn vern]} (peek (params))]
                        (rx/push! (get saves 2) (thp/save-response revn vern)))
                      (await (async/wait-for #(= [library library library file-id] (post-ids))
                                             "the next file saves after the library ACK" {:signal requests$}))
                      (rx/push! (get saves 3) (thp/save-response 0))
                      (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                                   "both files are saved"))
                      (t/is (= [library file-id] @settled))))

                  :failed-read
                  (do
                    (rx/error! (first reads) (ex-info "Read unavailable" {:type :gateway-error}))
                    (await (async/wait-for-store store #(false? (:loading (get-in @store path)))
                                                 "the failed read can be retried"))
                    (t/is (= [library] (post-ids)))
                    (t/is (nil? (get-in @store [:persistence :error])))
                    (ptk/emit! store (dps/linked-library-loaded scope (version 2 "Original")))
                    (await (async/wait-for #(= [library library] (mapv :id (file-reads requests)))
                                           "a new read takes over without sending a save" {:signal requests$}))
                    (rx/push! (second reads) (version 3 "Peer")))

                  :relink
                  (let [link' [load-id (uuid/next)]]
                    (ptk/emit! store (dwl/cleanup-unlinked-libraries file-id load-id {library link-id} {} [])
                               (register link')
                               (dps/linked-library-loaded (assoc scope :library-link-id link') (version 4 "Relinked"))
                               (notice 5))
                    (await (async/wait-for #(= [library library] (mapv :id (file-reads requests)))
                                           "the new link has a distinct pending read" {:signal requests$}))
                    (let [request (get-in @store path)]
                      (rx/push! (first reads) (version 99 "Obsolete"))
                      (await (async/settle))
                      (t/is (= request (get-in @store path)) "the old reply does not consume the new read")
                      (t/is (= link' (:library-link-id request)))
                      (t/is (= "Relinked" (thp/shape-name store library page shape)))
                      (t/is (= [library] (post-ids)))
                      (t/is (empty? @timers))
                      (t/is (nil? (get-in @store [:persistence :error])))))

                  (:terminal :relink-terminal)
                  (rx/push! (first reads) (version 3 "Peer"))

                  (:relink-terminal-replaced :relink-retry-replaced)
                  (do
                    (rx/push! (first reads) (assoc (version 3 "Replacement") :vern 2))
                    (await (async/wait-for-store store #(= 2 (get-in @store [:files library :vern]))
                                                 "the new link installs the replacement version"))
                    (await (async/settle))
                    (let [expected (if retry? [library library file-id] [library file-id])]
                      (t/is (empty? @settled) "discarding a failed request is not an acknowledgment")
                      (t/is (nil? (get-in @store [:persistence :error])) "the obsolete request no longer halts the queue")
                      (t/is (= expected (post-ids)) "the next file sends without another library POST")
                      (when (= expected (post-ids))
                        (rx/push! (get saves (if retry? 2 1)) (thp/save-response 0))
                        (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                                     "the next file settles normally"))
                        (t/is (= [file-id] @settled))))))
                (when (contains? #{:terminal :failed-read :relink-terminal} scenario)
                  (await (async/wait-for-store store #(= 3 (get-in @store [:files library :revn]))
                                               "the library read installs"))
                  (await (async/settle))
                  (t/is (= :error (get-in @store [:persistence :status])))
                  (t/is (= :params-validation (get-in @store [:persistence :error :code])))
                  (t/is (= [library] (post-ids)) "the failed request is not resent")
                  (t/is (empty? @timers))
                  (t/is (empty? @settled))
                  (t/is (= [:params-validation] (mapv (comp :code ex-data) @failures))
                        "the retained failure is reported exactly once")
                  (t/is (= "Local" (thp/shape-name store library page shape)) "pending edits still replay")
                  (t/is (= 2 (count (get-in @store [:persistence :queue])))))
                (finally
                  (rx/dispose! sub)))))))
       (fn [cmd _]
         (->> (case cmd
                :update-file-v2 (get saves (dec (swap! posts inc)) (rx/empty))
                :get-file (get reads (dec (swap! gets inc)) (rx/empty))
                (rx/empty))
              (rx/take 1)
              (rx/observe-on :async)))))))

(t/deftest ^:async a-same-version-library-read-continues-the-backoff-of-a-failed-save
  (await (check-same-version-read-after-save-failure :retry)))

(t/deftest ^:async a-same-version-library-read-does-not-resend-a-terminal-save
  (await (check-same-version-read-after-save-failure :terminal)))

(t/deftest ^:async a-failed-library-read-keeps-the-terminal-save-outcome-for-the-next-read
  (await (check-same-version-read-after-save-failure :failed-read)))

(t/deftest ^:async a-failed-save-read-cannot-resume-persistence-for-an-old-library-link
  (await (check-same-version-read-after-save-failure :relink)))

(t/deftest ^:async a-relinked-library-read-does-not-hold-the-old-links-backoff
  (await (check-same-version-read-after-save-failure :relink-get-first)))

(t/deftest ^:async an-old-links-backoff-can-expire-before-the-relinked-library-read-finishes
  (await (check-same-version-read-after-save-failure :relink-backoff-first)))

(t/deftest ^:async a-terminal-save-from-an-old-link-is-handled-before-the-relinked-library-read
  (await (check-same-version-read-after-save-failure :relink-terminal)))

(t/deftest ^:async a-relinked-replacement-releases-an-old-links-retry-without-an-acknowledgment
  (await (check-same-version-read-after-save-failure :relink-retry-replaced)))

(t/deftest ^:async a-relinked-replacement-releases-the-halt-for-an-old-links-terminal-failure
  (await (check-same-version-read-after-save-failure :relink-terminal-replaced)))

(defn- check-uncertain-retry
  "Loses the first POST's answer, then delivers the retry's outcome and
  the server snapshot independently. A late first write is held past
  the GET instead of being included in that snapshot."
  [outcome & [failure]]
  (let [first-answer (rx/subject)
        retry-answer (rx/subject)
        read-answer  (rx/subject)
        backoff      (rx/subject)
        posts        (atom 0)]
    (with-persistence
      (^:async fn [{:keys [file-id session-id requests requests$ store failures]}]
        (await
         (mock/with-mocks*
           {rx/timer (mock/stub (fn [ms] (if (= 2000 ms) backoff (rx/subject))))}
           (let [page-id    (uuid/next)
                 shape-id   (uuid/next)
                 previous   (thp/rename-commit file-id page-id shape-id "Original" "Previously saved")
                 first-edit (thp/rename-commit file-id page-id shape-id "Previously saved" "First edit")
                 last-edit  (thp/rename-commit file-id page-id shape-id "First edit" "Second edit")
                 group      (:undo-group @previous)
                 grouped    #(ptk/data-event ::dch/commit (assoc @% :undo-group group))
                 late?      (= outcome :late-first)
                 server     (atom {:id file-id :vern 0 :revn 0
                                   :data (thp/file-data page-id shape-id "Previously saved")})
                 write-row  (fn [{:keys [changes]}]
                              (swap! server #(-> %
                                                 (update :revn inc)
                                                 (update :data cpc/process-changes changes false))))
                 row        (fn [revn changes]
                              {:id (uuid/next) :file-id file-id :revn revn
                               :session-id session-id :changes (vec changes)})
                 already    (row 1 (concat (:redo-changes @first-edit) (:redo-changes @last-edit)))
                 retried    (row (if late? 1 2)
                                 (if (= outcome :partial)
                                   (:redo-changes @first-edit)
                                   (:changes already)))
                 repair     (row 3 [(thp/rename page-id shape-id "Repaired")])
                 recovery   (thp/recovery :wait 0 [already])
                 answer     (case outcome
                              :total (assoc (thp/rejection (:id @first-edit) (:id @last-edit))
                                            :revn 1 :recovery recovery)
                              :partial (assoc (thp/rejection (:id @last-edit))
                                              :revn 1 :recovery recovery
                                              :written [(thp/written-row :edit retried)])
                              :repaired {:revn 1 :vern 0 :recovery recovery
                                         :written [(thp/written-row :edit retried)
                                                   (thp/written-row :repair repair)]
                                         :repair (select-keys repair [:id :revn :changes])}
                              :late-first (assoc (thp/save-response 0) :written [(thp/written-row :edit retried)])
                              (assoc (thp/save-response 1) :written [(thp/written-row :edit retried)]
                                     :recovery recovery))
                 read-revn  (inc (or (:revn (peek (:written answer))) (:revn answer)))
                 batch      (mapv (fn [edit]
                                    {:commit-id (:id @edit) :base-revn 0 :undo-group group :tags []
                                     :changes (:redo-changes @edit)})
                                  [first-edit last-edit])]
             (ptk/emit! store (thp/open-file file-id page-id (thp/file-data page-id shape-id "Second edit"))
                        #(-> %
                             (assoc-in [:files file-id :vern] 0)
                             (assoc-in [:persistence :saved] [@previous]))
                        (grouped first-edit) (grouped last-edit) ::dps/force-persist)
             (await (async/wait-for #(= 1 (count (sent-commits requests))) "the first POST is sent"
                                    {:signal requests$}))
             (when-not late? (write-row already))
             (rx/error! first-answer (ex-info "The first save answer failed" (or failure {:type :gateway-error})))
             (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                          "the first result is uncertain"))
             (when failure
               (t/is (true? (get-in @store [:persistence :index (:id @first-edit) ::dps/uncertain]))
                     "a SQL timeout can reach the client after the save committed"))
             (rx/push! backoff :tick)
             (await (async/wait-for #(= 2 (count (sent-commits requests))) "the retry POST is sent"
                                    {:signal requests$}))
             (t/is (= [batch batch] (sent-commits requests)) "retry keeps each ID and its forward changes")

             (t/is (= (:revn answer) (:revn @server)) "the retry reports the base it read")
             (when (seq (:written answer)) (write-row retried))
             (when (:repair answer) (write-row repair))
             ;; This later peer value must win over every visible save and repair.
             (write-row {:changes [(thp/rename page-id shape-id "Peer edit")]})
             (rx/push! retry-answer answer)
             (await (async/wait-for #(seq (file-reads requests)) "the retry result triggers a GET"
                                    {:signal requests$}))
             (t/is (= [file-id] (mapv :id (file-reads requests))))
             (t/is (seq (get-in @store [:persistence :queue])) "the head waits for the GET")
             (t/is (= "Second edit" (thp/shape-name store file-id page-id shape-id))
                   "no absolute undo changes the view before the GET")

             (rx/push! read-answer @server)
             (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                      (empty? (get-in @store [:persistence :queue])))
                                          "the reconciled snapshot settles the queue"))
             (t/is (= "Peer edit" (thp/shape-name store file-id page-id shape-id)))
             (t/is (= read-revn (get-in @store [:files file-id :revn])))
             (when-let [kept ({:partial 2 :total 1} outcome)]
               (t/is (= kept (some-> @failures first ex-data :kept-saved))
                     "the rejection reports the saved changes that were not compensated"))

             (when late?
               (write-row already)
               (t/is (= (inc read-revn) (:revn @server)) "the first POST can still write")
               (t/is (= "Second edit" (get-in @server [:data :pages-index page-id :objects shape-id :name])))
               (t/is (= "Peer edit" (thp/shape-name store file-id page-id shape-id))
                     "the GET cannot install a write that had not happened yet"))
             (t/is (empty? (get-in @store [:persistence :buffer])) "no compensation is buffered")
             (ptk/emit! store ::dps/force-persist)
             (await (async/settle))
             (t/is (= [batch batch] (sent-commits requests)) "no compensation or other extra POST")
             (t/is (= 1 (count (file-reads requests))) "no extra GET")))))
      (fn [cmd _]
        (let [answer (case cmd
                       :update-file-v2 (case (swap! posts inc) 1 first-answer 2 retry-answer (rx/subject))
                       :get-file read-answer
                       (rx/of nil))]
          (->> answer (rx/take 1) (rx/observe-on :async)))))))

(t/deftest ^:async a-successful-retry-after-a-lost-answer-reconciles
  (await (check-uncertain-retry :success)))

(t/deftest ^:async a-repaired-retry-after-a-lost-answer-reconciles
  (await (check-uncertain-retry :repaired)))

(t/deftest ^:async a-partly-rejected-retry-reconciles-without-compensation
  (await (check-uncertain-retry :partial)))

(t/deftest ^:async a-wholly-rejected-retry-reconciles-without-compensation
  (await (check-uncertain-retry :total)))

(t/deftest ^:async a-wholly-rejected-retry-after-a-statement-timeout-reconciles
  (await (check-uncertain-retry :total {:type :server-error :code :statement-timeout})))

(t/deftest ^:async a-partly-rejected-retry-after-a-statement-timeout-reconciles
  (await (check-uncertain-retry :partial {:type :server-error :code :statement-timeout})))

(t/deftest ^:async reconciliation-cannot-see-a-first-attempt-that-commits-after-the-get
  (await (check-uncertain-retry :late-first)))

(defn- check-gateway-response-retries
  "Answers the first send with a proxy error page for `status`, built by the
  real `rp/handle-response`, and the retry with a valid revision. The save
  must take the retry path and land, never halt in `:error`."
  [status]
  (let [calls (atom 0)]
    (with-persistence
      (^:async fn [{:keys [file-id failures requests store]}]
        (await
         (mock/with-mocks*
           {rx/timer (mock/stub instant-backoff)}
           (ptk/emit! store (local-commit file-id) ::dps/force-persist)
           (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                    (empty? (get-in @store [:persistence :queue])))
                                        (str "a " status " is retried and the save lands")))
           (t/is (= 2 (count @requests)) "the proxy error plus one retry")
           (t/is (empty? @failures) "a retried proxy error never reaches the failure toast"))))
      (fn [_ _]
        (if (= 1 (swap! calls inc))
          (rp/handle-response {:status status
                               :headers {"content-type" "text/html"}
                               :body "<html><body>Gateway Timeout</body></html>"
                               :uri "https://penpot.example.com/api/main/methods/update-file"})
          (rx/of (thp/save-response 0)))))))

;; Variant: the proxy in front of the backend timed out.
(t/deftest ^:async gateway-timeout-save-is-retried
  (await (check-gateway-response-retries 504)))

;; Variant: Cloudflare gave up waiting for the origin.
(t/deftest ^:async cloudflare-origin-timeout-save-is-retried
  (await (check-gateway-response-retries 524)))

(defn- check-busy-server-response-retries
  "Answers the first send with `response`, a refusal the backend wrote
  because it was busy, built by the real `rp/handle-response`, and the retry
  with a valid revision. The save was never applied, so it must take the
  retry path and land, never halt in `:error`."
  [response]
  (let [calls (atom 0)]
    (with-persistence
      (^:async fn [{:keys [file-id failures requests store]}]
        (await
         (mock/with-mocks*
           {rx/timer (mock/stub instant-backoff)}
           (ptk/emit! store (local-commit file-id) ::dps/force-persist)
           (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                    (empty? (get-in @store [:persistence :queue])))
                                        (str "a busy " (:status response) " is retried and the save lands")))
           (t/is (= 2 (count @requests)) "the busy answer plus one retry")
           (t/is (empty? @failures) "a retried busy answer never reaches the failure toast"))))
      (fn [_ _]
        (if (= 1 (swap! calls inc))
          (rp/handle-response (assoc response :uri "https://penpot.example.com/api/main/methods/update-file"))
          (rx/of (thp/save-response 0)))))))

;; Variant: the save waited too long for a concurrency slot (no body).
(t/deftest ^:async concurrency-limit-save-is-retried
  (await (check-busy-server-response-retries {:status 429 :body nil})))

;; Variant: the database cancelled the save while it waited for the file lock.
(t/deftest ^:async statement-timeout-save-is-retried
  (await (check-busy-server-response-retries
          {:status 504
           :body {:type :server-error
                  :code :statement-timeout
                  :hint "The operation took too long and was cancelled"}})))

;; Variant: the database ended the save's transaction after it sat idle.
(t/deftest ^:async idle-transaction-timeout-save-is-retried
  (await (check-busy-server-response-retries
          {:status 504
           :body {:type :server-error
                  :code :idle-in-transaction-timeout
                  :hint "The transaction was idle too long and was cancelled"}})))

;; Scenario: every save answer is a 429, the profile's save permit being
;; held by another save. The connection is fine. Proves: the reconnect
;; notice and, once the backoff is spent, the slow-cycle notice both say the
;; server is busy instead of that the connection was lost.
(t/deftest ^:async a-busy-server-gets-its-own-retry-notices
  (let [timer-s (rx/subject)
        hints   (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer     (mock/stub (fn [ms]
                                       (if (= ms dps/slow-retry-delay-ms)
                                         (rx/subject)
                                         timer-s)))
             errors/flash (fn [& {:keys [hint]}]
                            (swap! hints conj hint)
                            (js/Promise.resolve nil))
             i18n/tr      (fn ([key] (str "translated:" key)) ([key & _] (str "translated:" key)))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= 1 (get-in @store [:persistence :attempts]))
                                         "the first answer starts the retries"))
            (t/is (= "translated:errors.save-retrying-busy"
                     (get-in @store [:notification :content])))
            (doseq [n [2 3 4]]
              (rx/push! timer-s :tick)
              (await (async/wait-for #(= n (count @requests)) "the retry is sent" {:signal requests$})))
            (await (async/wait-for #(seq @hints) "the slow-cycle notice"))
            (t/is (= ["translated:errors.save-still-retrying-busy"] @hints))
            (rx/end! timer-s))))
       (fn [_ _]
         (rp/handle-response {:status 429
                              :body nil
                              :uri "https://penpot.example.com/api/main/methods/update-file"}))))))

;; Scenario: the backend fails the save for any other reason. Proves: only
;; the busy-server codes retry; a server defect stops saving at once.
(t/deftest ^:async other-server-errors-stay-terminal
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests store]}]
       (await
        (mock/with-mocks*
          {rx/timer (mock/stub instant-backoff)}
          (ptk/emit! store (local-commit file-id) ::dps/force-persist)
          (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                       "the save fails"))
          (t/is (= :server-error (get-in @store [:persistence :error :cause-type])))
          (t/is (= 1 (count @requests)) "no retry"))))
     (fn [_ _]
       (rp/handle-response {:status 500
                            :body {:type :server-error :code :unhandled}
                            :uri "https://penpot.example.com/api/main/methods/update-file"})))))

;; Scenario: every send fails transiently. The 2s / 8s / 20s retries fire
;; and then the failure falls through to the exact terminal path: `:error`
;; carrying the cause, queue intact, one flash. Proves: the budget bounds
;; the episode (4 sends) and exhaustion is today's terminal behavior.
(t/deftest ^:async retry-exhaustion-goes-terminal
  (let [delays (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id failures requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (swap! delays conj ms) (instant-backoff ms)))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            ;; The predicate reads both the store and the request counter, so it
            ;; passes the merged signal; the wrapper only provides the store one.
            (await (async/wait-for #(and (= :error (get-in @store [:persistence :status]))
                                         (= 4 (count @requests)))
                                   "retries exhaust into terminal error"
                                   {:signal (rx/merge requests$ (ptk/input-stream store))}))
            (t/is (= :error (get-in @store [:persistence :status])))
            (t/is (= :save-failed (get-in @store [:persistence :error :code])))
            (t/is (= 1 (count (get-in @store [:persistence :queue]))))
            (t/is (= [2000 8000 20000 dps/slow-retry-delay-ms] @delays)
                  "the backoff schedule fires in order, then the slow cycle is armed")
            (t/is (= 1 (count @failures)) "exhaustion flashes exactly once"))))
       (fn [_ _] (rx/throw (ex-info "offline" {:type :offline})))))))

;; Scenario: a retry timer fires while the replacement request is still in
;; flight. The timer is driven by hand: fail the first send, let the
;; online signal resend the head (hanging), then fire the pending timer.
;; Proves: the firing is skipped instead of double-sending the same commit.
(t/deftest ^:async retry-skips-resend-while-previous-request-is-in-flight
  (let [calls   (atom 0)
        delays  (atom [])
        timer-s (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (swap! delays conj ms) timer-s))}
            ;; Phase 1 — first send fails transiently; the retry pends on
            ;; the hand-fired timer.
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                         "transient failure retries"))
            (t/is (= 1 (count @requests)))
            ;; Phase 2 — the online signal resends the head under the live
            ;; episode (status stays :retrying), hanging in flight.
            (ptk/emit! store (#'dps/resume-on-online))
            (await (async/wait-for #(= 2 (count @requests)) "online resends" {:signal requests$}))
            (t/is (= :retrying (get-in @store [:persistence :status])))
            (t/is (= 1 (get-in @store [:persistence :attempts])))
            ;; Phase 3 — the pending timer fires into the in-flight request:
            ;; skipped, never a third send.
            (rx/push! timer-s :tick)
            (await (async/settle))
            (t/is (= 2 (count @requests)) "no double-send while in flight")
            (t/is (= :retrying (get-in @store [:persistence :status])))
            (t/is (= 1 (count (get-in @store [:persistence :queue]))))
            (rx/end! timer-s))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           (rx/throw (ex-info "offline" {:type :offline}))
           (rx/subject)))))))

;; Scenario: a persist-commit arrives with a superseded episode token after
;; a transient failure. Without the token guard it would send outside the
;; backoff schedule; with it, nothing happens. Proves: stale retry timers
;; stay silent.
(t/deftest ^:async stale-retry-token-stays-silent
  (await
   (with-persistence
     (^:async fn [{:keys [file-id requests store]}]
       (await
        (mock/with-mocks*
          {rx/timer (mock/stub (fn [_] (rx/subject)))}
          (ptk/emit! store (local-commit file-id) ::dps/force-persist)
          (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                       "transient failure retries"))
          (t/is (= 1 (count @requests)))
          (ptk/emit! store (#'dps/persist-commit
                            (peek (get-in @store [:persistence :queue]))
                            {:token (uuid/next)}))
          (await (async/settle))
          (t/is (= 1 (count @requests)) "stale token sends nothing")
          (t/is (= :retrying (get-in @store [:persistence :status])))
          (t/is (nil? (get-in @store [:persistence :error]))))))
     (fn [_ _] (rx/throw (ex-info "offline" {:type :offline}))))))

;; Scenario: a new edit lands while the episode waits on its backoff timer.
;; The edit only joins the queue: nothing is sent and no attempt is spent
;; until the timer fires. The retry then saves the head and the runner
;; sends the new edit after it. Proves: edits during an episode never
;; bypass the backoff nor consume the retry budget.
(t/deftest ^:async new-edit-during-retry-waits-for-the-backoff
  (let [calls   (atom 0)
        delays  (atom [])
        timer-s (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (swap! delays conj ms) timer-s))}
            ;; Phase 1 — first send fails transiently; the retry pends on
            ;; the hand-fired timer.
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                         "transient failure retries"))
            (t/is (= 1 (count @requests)))
            ;; Phase 2 — a new edit joins the queue without resending.
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= 2 (count (get-in @store [:persistence :queue])))
                                         "second edit is queued"))
            (await (async/settle))
            (t/is (= 1 (count @requests)) "the edit does not resend the head")
            (t/is (= 1 (get-in @store [:persistence :attempts])) "no attempt is spent")
            (t/is (= [2000] @delays) "the pending backoff is kept")
            (t/is (= :retrying (get-in @store [:persistence :status])))
            ;; Phase 3 — the timer fires: the head saves, then the new edit.
            (rx/push! timer-s :tick)
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (empty? (get-in @store [:persistence :queue])))
                                         "both edits save"))
            (t/is (= 3 (count @requests)) "failed send, retry, then the new edit")
            (let [[first-batch retry-batch edit-batch] (sent-commits requests)]
              (t/is (every? #(uuid? (:commit-id (first %))) [first-batch retry-batch edit-batch]))
              (t/is (= first-batch retry-batch) "the retry resends the head")
              (t/is (not= (:commit-id (first retry-batch))
                          (:commit-id (first edit-batch)))
                    "the new edit is sent after the head"))
            (rx/end! timer-s))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           (rx/throw (ex-info "offline" {:type :offline}))
           (rx/of (thp/save-response 0))))))))

;; Scenario: a transient failure raises the reconnect notice; the retry
;; then succeeds. The timer is driven by hand so the test observes the
;; episode mid-flight: one visible notice (the store holds a single toast,
;; so episodes never stack), gone once the save lands. Proves: exactly one
;; notice per episode, hidden on recovery.
(t/deftest ^:async retry-shows-a-single-reconnect-notice-until-saved
  (let [calls   (atom 0)
        timer-s (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [_] timer-s))
             i18n/tr  (mock/stub #(str "translated:" %))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= 1 (get-in @store [:persistence :attempts]))
                                         "first attempt fails into retrying"))
            (let [notice (get @store :notification)]
              (t/is (map? notice) "a single notice is visible, never stacked"))
            (t/is (= :persistence-reconnecting (get-in @store [:notification :tag])))
            (t/is (= "translated:errors.save-retrying"
                     (get-in @store [:notification :content])))
            (rx/push! timer-s :tick)
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (nil? (get @store :notification)))
                                         "save hides the notice"))
            (t/is (= :saved (get-in @store [:persistence :status])))
            (t/is (nil? (get @store :notification)) "recovery is silent")
            (rx/end! timer-s))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           (rx/throw (ex-info "offline" {:type :offline}))
           (rx/of (thp/save-response 0))))))))

;; Scenario: every send fails transiently with instant timers. Exhaustion
;; takes the terminal path, which hides the reconnect notice explicitly
;; before flashing. Proves: no stale notice survives a terminal failure.
(t/deftest ^:async retry-exhaustion-hides-the-reconnect-notice
  (await
   (with-persistence
     (^:async fn [{:keys [file-id store]}]
       (await
        (mock/with-mocks*
          {rx/timer (mock/stub instant-backoff)}
          (ptk/emit! store (local-commit file-id) ::dps/force-persist)
          (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                       "retries exhaust into terminal error"))
          (t/is (= :error (get-in @store [:persistence :status])))
          (t/is (nil? (get @store :notification))
                "the terminal path hides the reconnect notice"))))
     (fn [_ _] (rx/throw (ex-info "offline" {:type :offline}))))))

;; Scenario: a retrying episode waits on its backoff timer when the browser
;; reports connectivity back. The pending timer never fires, so only the
;; online signal can resume: the head resends under the live episode and,
;; once answered, the file saves. A second online signal with an empty
;; queue sends nothing. Proves: reconnect resumes promptly without
;; terminal failures staying terminal.
(t/deftest ^:async online-event-resumes-a-retrying-episode
  (let [calls    (atom 0)
        timer-s  (rx/subject)
        second-s (atom nil)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [_] timer-s))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                         "transient failure retries"))
            (t/is (= 1 (count @requests)))
            (ptk/emit! store (#'dps/resume-on-online))
            (await (async/wait-for #(= 2 (count @requests)) "online resends" {:signal requests$}))
            (t/is (= 2 (count @requests)))
            (t/is (= :retrying (get-in @store [:persistence :status])))
            (t/is (= 1 (get-in @store [:persistence :attempts])))
            (rx/push! @second-s (thp/save-response 0))
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (empty? (get-in @store [:persistence :queue])))
                                         "resumed save lands"))
            (t/is (= :saved (get-in @store [:persistence :status])))
            (ptk/emit! store (#'dps/resume-on-online))
            (await (async/settle))
            (t/is (= 2 (count @requests)) "online with an empty queue sends nothing")
            (rx/end! timer-s))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           (rx/throw (ex-info "offline" {:type :offline}))
           (let [s (rx/subject)] (reset! second-s s) s)))))))

(defn- audit-events
  "The audit events (report emissions) out of everything collected through
  the `st/emit!` double. Discriminates by `ptk/type`, which is total (never
  throws)."
  [events]
  (filter #(= ::ev/event (ptk/type %)) events))

;; Scenario: the `online` event arrives while a retry request is already in
;; flight. The first send fails transiently, the retry timer resends
;; (hanging), then connectivity reports back mid-flight. Proves: the online
;; entry point honors the in-flight guard instead of double-sending — the
;; same guard as the retry-timer path, through `resume-on-online` ->
;; `run-persistence-task`.
(t/deftest ^:async online-event-does-not-resend-an-in-flight-request
  (let [calls   (atom 0)
        timer-s (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [_] timer-s))}
            ;; Phase 1 — first send fails transiently; the retry pends on
            ;; the hand-fired timer.
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                         "transient failure retries"))
            (t/is (= 1 (count @requests)))
            ;; Phase 2 — the retry timer fires and resends the head,
            ;; hanging in flight.
            (rx/push! timer-s :tick)
            (await (async/wait-for #(= 2 (count @requests)) "retry resends" {:signal requests$}))
            (t/is (= :retrying (get-in @store [:persistence :status])))
            ;; Phase 3 — online arrives mid-flight: silent, never a third send.
            (ptk/emit! store (#'dps/resume-on-online))
            (await (async/settle))
            (t/is (= 2 (count @requests)) "online sends nothing while in flight")
            (t/is (= :retrying (get-in @store [:persistence :status])))
            (rx/end! timer-s))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           (rx/throw (ex-info "offline" {:type :offline}))
           (rx/subject)))))))

;; Scenario: the same file stalls twice, more than a governor window apart
;; (scripted clock). Each stall emits its own report: the second is a new
;; episode, not a suppressed duplicate of the first. Proves: identical
;; stall causes coalesce only inside the window.
;;
;; Note: unlike `with-watchdog`, the real `submit-report` runs here (only
;; `generate-report` stays doubled), so the test exercises the governor,
;; the thunk contract and the emit path end to end.
(t/deftest ^:async repeated-stalls-across-windows-emit-each-report
  (let [clock     (atom 0)
        ticks     (rx/subject)
        response  (rx/subject)
        requests  (atom [])
        requests$ (rx/subject)
        causes    (atom [])
        events    (atom [])
        file-id   (uuid/next)
        store     (ptk/store {:state {:current-file-id file-id
                                      :permissions {:can-edit true}
                                      :files {file-id {:id file-id :revn 0}}}
                              :on-error #(t/is false (str %))})]
    (errors/reset-report-governor!)
    (await
     (mock/with-mocks*
       {ct/now                 (mock/stub #(ct/inst @clock))
        rx/interval            (mock/stub (fn [_] ticks))
        rp/cmd!                (mock/stub (fn [cmd params]
                                            (let [entry {:cmd cmd :params params}]
                                              (swap! requests conj entry)
                                              (rx/push! requests$ entry))
                                            (->> response (rx/take 1) (rx/observe-on :async))))
        st/state               store
        errors/generate-report (fn [cause & _]
                                 (swap! causes conj cause)
                                 "report")
        st/emit!               (mock/stub (fn [& emitted] (swap! events into emitted)))
        rt/get-current-href    (constantly "https://penpot.example.com/#/workspace")
        st/ongoing-tasks       (atom #{})}
       (try
         (ptk/emit! store (dps/initialize-persistence))
         ;; Phase 1 — the first stall reports once.
         (ptk/emit! store (local-commit file-id) ::dps/force-persist)
         (reset! clock 300001)
         (rx/push! ticks :tick)
         (await (async/wait-for #(= 1 (count (audit-events @events)))
                                "first stall reports"))
         (t/is (= 1 (count @requests)))
         ;; Phase 2 — the save lands, resetting the stall clock; a new
         ;; edit stalls again, over a governor window later.
         (rx/push! response (thp/save-response 0))
         (await (async/wait-for-store store #(= :saved (get-in @store [:persistence :status]))
                                      "first save lands"))
         (ptk/emit! store (local-commit file-id) ::dps/force-persist)
         (await (async/wait-for #(= 2 (count @requests)) "second edit is sent" {:signal requests$}))
         (reset! clock (+ 300001 errors/report-window-ms 300001))
         (rx/push! ticks :tick)
         (await (async/wait-for #(= 2 (count (audit-events @events)))
                                "second stall reports"))
         (let [audits (audit-events @events)]
           (t/is (= 2 (count audits)))
           (t/is (= 2 (count @causes)) "each granted stall builds its report")
           (t/is (every? #(= 1 (:occurrences (deref %))) audits)
                 "each stall is a fresh emission, never a coalesced repeat"))
         (finally
           (rx/dispose! store)
           (rx/end! ticks)
           (rx/end! requests$)
           (rx/end! response)))))))

;; Scenario: the first send never answers. The request timeout fails it as
;; a transient error, and the retry resends the same commit and saves. The
;; timeout is shortened by wrapping the real operator. Proves: a hung save
;; does not block the queue.
(t/deftest ^:async hung-save-request-times-out-and-retries
  (let [calls    (atom 0)
        timeouts (atom [])
        timeout  rx/timeout]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (await
          (mock/with-mocks*
            {rx/timer   (mock/stub instant-backoff)
             rx/timeout (mock/stub (fn [ms with ob]
                                     (swap! timeouts conj ms)
                                     (timeout 0 with ob)))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (empty? (get-in @store [:persistence :queue])))
                                         "the retry saves the file"))
            (t/is (= 2 (count @requests)) "hung send plus one retry")
            (t/is (apply = (sent-commits requests))
                  "both sends carry the same commits")
            (t/is (= [420000 420000] @timeouts) "every send gets the 7 minute timeout"))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           (rx/subject)
           (rx/of (thp/save-response 0))))))))

;; ---------------------------------------------------------------------------
;; slow cycle
;; ---------------------------------------------------------------------------

(defn- slow-cycle-timer
  "Timer double: the backoff delays fire at once, and every slow cycle waits
  on a subject collected in `cycles`, so the test fires them one by one. When
  `cycles$` is given, each new subject is also emitted there, so a wait can
  resolve on the cycle being armed instead of polling the atom."
  [cycles & [cycles$]]
  (fn [ms]
    (if (= ms dps/slow-retry-delay-ms)
      (let [cycle-s (rx/subject)]
        (swap! cycles conj cycle-s)
        (when (some? cycles$) (rx/push! cycles$ cycle-s))
        cycle-s)
      (rx/of :tick))))

;; Scenario: the backoff is spent while the network is down. The queue keeps
;; trying on the slow cycle, one send per cycle, without warning the user
;; again, and saves once the network is back. Proves: a session outlasting
;; the backoff still recovers on its own.
(t/deftest ^:async a-spent-backoff-keeps-trying-on-a-slow-cycle
  (let [calls   (atom 0)
        cycles  (atom [])
        cycles$ (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id failures requests store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (slow-cycle-timer cycles cycles$))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            ;; The predicate reads both the store and the cycle counter, so it
            ;; passes the merged signal; the wrapper only provides the store one.
            (await (async/wait-for #(and (= :error (get-in @store [:persistence :status]))
                                         (= 1 (count @cycles)))
                                   "the spent backoff arms the slow cycle"
                                   {:signal (rx/merge cycles$ (ptk/input-stream store))}))
            (t/is (= 4 (count @requests)))
            (t/is (= 1 (count @failures)))

            (rx/push! (last @cycles) :tick)
            (await (async/wait-for #(= 2 (count @cycles))
                                   "a failed slow attempt arms the next cycle"))
            (t/is (= 5 (count @requests)) "a slow cycle sends once")
            (t/is (= :error (get-in @store [:persistence :status])))
            (t/is (= 1 (count @failures)) "the user is not warned again")

            ;; The warning the first failure left on screen.
            (ptk/emit! store #(assoc % :notification {:tag errors/persistence-failed-tag
                                                      :level :error}))
            (rx/push! (last @cycles) :tick)
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (empty? (get-in @store [:persistence :queue])))
                                         "the slow attempt saves"))
            (t/is (= 6 (count @requests)))
            (t/is (apply = (sent-commits requests))
                  "every attempt carries the same commits")
            (t/is (nil? (get-in @store [:persistence :recovering])))
            (t/is (nil? (get-in @store [:persistence :failing-since])))
            (t/is (nil? (get @store :notification))
                  "the failure warning goes away once the save lands"))))
       (fn [_ _]
         (if (< (swap! calls inc) 6)
           (rx/throw (ex-info "offline" {:type :offline}))
           (rx/of (thp/save-response 0))))))))

;; Scenario: the network stays down past the backoff, so the slow cycle
;; takes over. The workspace stays read-only through each slow attempt,
;; including while one is in flight, and goes back to editable once one
;; lands. Proves: the lock follows the failure, not the status flips of
;; the slow cycle.
(t/deftest ^:async the-slow-cycle-keeps-the-workspace-locked-until-a-save-lands
  (let [calls     (atom 0)
        cycles    (atom [])
        cycles$   (rx/subject)
        attempt-s (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (slow-cycle-timer cycles cycles$))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            ;; Same as above: the predicate also reads the cycle counter.
            (await (async/wait-for #(and (= 1 (count @cycles))
                                         (some? (get-in @store [:workspace-global :persistence-lock])))
                                   "the spent backoff locks the workspace"
                                   {:signal (rx/merge cycles$ (ptk/input-stream store))}))
            (t/is (true? (get-in @store [:workspace-global :read-only?])))
            (t/is (dps/save-retrying? (:persistence @store)))

            (rx/push! (last @cycles) :tick)
            (await (async/wait-for #(= 5 @calls) "the slow attempt is sent"))
            (await (async/settle))
            (t/is (= :saving (get-in @store [:persistence :status])))
            (t/is (some? (get-in @store [:workspace-global :persistence-lock]))
                  "a slow attempt in flight keeps the lock")

            (rx/push! attempt-s (thp/save-response 0))
            (await (async/wait-for-store store #(nil? (get-in @store [:workspace-global :persistence-lock]))
                                         "the landed save lifts the lock"))
            (t/is (false? (get-in @store [:workspace-global :read-only?]))))))
       (fn [_ _]
         (if (< (swap! calls inc) 5)
           (rx/throw (ex-info "offline" {:type :offline}))
           (->> attempt-s (rx/take 1) (rx/observe-on :async))))))))

;; Scenario: a gateway error outlasts the backoff, then the proxy recovers.
;; Proves: each gateway status takes the slow cycle and saves the held edit.
(t/deftest ^:async a-gateway-error-arms-the-slow-cycle
  (doseq [status [504 520 521 522 523 524]]
    (let [calls  (atom 0)
          cycles (atom [])]
      (await
       (with-persistence
         (^:async fn [{:keys [file-id requests store]}]
           (await
            (mock/with-mocks*
              {rx/timer (mock/stub (slow-cycle-timer cycles))}
              (ptk/emit! store (local-commit file-id) ::dps/force-persist)
              (await (async/wait-for #(= 1 (count @cycles))
                                     (str status " arms the slow cycle")))
              (t/is (= 4 (count @requests)))
              (t/is (= :gateway-error (get-in @store [:persistence :error :cause-type])))
              (t/is (= 1 (count (get-in @store [:persistence :queue]))))

              (rx/push! (last @cycles) :tick)
              (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                       (empty? (get-in @store [:persistence :queue])))
                                           (str status " recovers on the slow cycle")))
              (t/is (= 5 (count @requests)))
              (t/is (apply = (sent-commits requests))
                    "the slow cycle saves the held commit"))))
         (fn [_ _]
           (if (<= (swap! calls inc) 4)
             (rp/handle-response {:status status :body "<html>Gateway error</html>" :uri "/api"})
             (rx/of (thp/save-response 0)))))))))

;; Scenario: a save fails for a reason no attempt can get past. Proves: only
;; transport failures arm the slow cycle.
(t/deftest ^:async a-terminal-failure-does-not-arm-the-slow-cycle
  (let [cycles (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (slow-cycle-timer cycles))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                         "the save fails"))
            (await (async/settle))
            (t/is (= 1 (count @requests)))
            (t/is (empty? @cycles)))))
       (fn [_ _] (rx/throw (ex-info "Validation failed" {:type :validation})))))))

;; Scenario: a gateway answers 504 only after its own timeout, while the
;; backend may still be applying the save. Proves: slow failures below the
;; limit still arm the slow cycle; at the limit the save stops being sent,
;; even with backoff retries left, and recovery releases it instead of
;; sending it again.
(t/deftest ^:async slow-failures-stop-the-slow-cycle-at-the-limit
  (doseq [[slow-count armed?] [[(dec dps/max-slow-failures) true]
                               [dps/max-slow-failures false]]]
    (let [clock  (atom 0)
          calls  (atom 0)
          cycles (atom [])]
      (await
       (with-persistence
         (^:async fn [{:keys [file-id requests store]}]
           (await
            (mock/with-mocks*
              {rx/timer (mock/stub (slow-cycle-timer cycles))
               ct/now   (mock/stub #(ct/inst @clock))}
              (ptk/emit! store (local-commit file-id) ::dps/force-persist)
              (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                           (str slow-count " slow failures spend the backoff")))
              (await (async/settle))
              (t/is (= (if armed? 4 slow-count) (count @requests))
                    "the backoff sends no attempt past the limit")
              (t/is (= slow-count (get-in @store [:persistence :slow-failures])))
              (t/is (= (if armed? 1 0) (count @cycles))
                    (str slow-count " slow failures " (if armed? "arm" "do not arm") " the slow cycle"))

              (when-not armed?
                (ptk/emit! store (ptk/data-event :app.main.data.common/change-team-role))
                (await (async/wait-for-store store #(empty? (get-in @store [:persistence :queue]))
                                             "recovery releases the held edit"))
                (t/is (= slow-count (count @requests)) "the released edit is not sent again")))))
         (fn [_ _]
           (when (<= (swap! calls inc) slow-count)
             (swap! clock + dps/slow-failure-ms))
           (rp/handle-response {:status 504 :body "<html>Gateway timeout</html>" :uri "/api"})))))))

;; Scenario: the slow cycle is still failing when the retry window closes.
;; Proves: the cycle gives up, keeping the edits queued.
(t/deftest ^:async the-slow-cycle-stops-when-the-retry-window-closes
  (let [clock  (atom 0)
        cycles (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (slow-cycle-timer cycles))
             ct/now   (mock/stub #(ct/inst @clock))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @cycles)) "the slow cycle is armed"))

            (reset! clock (+ dps/retry-give-up-ms 1000))
            (rx/push! (last @cycles) :tick)
            (await (async/wait-for #(= 5 (count @requests)) "the last slow attempt" {:signal requests$}))
            (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                         "the attempt fails"))
            (await (async/settle))
            (t/is (= 1 (count @cycles)) "no further cycle is armed")
            (t/is (= 1 (count (get-in @store [:persistence :queue]))))
            (t/is (not (dps/save-retrying? (:persistence @store)))
                  "the stopped cycle no longer reads as retrying"))))
       (fn [_ _] (rx/throw (ex-info "offline" {:type :offline})))))))

;; Scenario: the backoff fails fast (offline), then every slow-cycle attempt
;; fails slowly until the limit. Proves: the cycle stops at the limit and
;; the failure no longer reads as retrying, so the banner shows the stopped
;; copy.
(t/deftest ^:async a-slow-cycle-stopped-at-the-limit-is-no-longer-retrying
  (let [clock  (atom 0)
        calls  (atom 0)
        cycles (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (slow-cycle-timer cycles))
             ct/now   (mock/stub #(ct/inst @clock))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @cycles)) "the fast backoff arms the slow cycle"))
            (doseq [n (range 1 dps/max-slow-failures)]
              (rx/push! (last @cycles) :tick)
              (await (async/wait-for #(= (inc n) (count @cycles))
                                     (str "slow failure " n " arms the next cycle"))))
            (t/is (dps/save-retrying? (:persistence @store)))
            (rx/push! (last @cycles) :tick)
            (await (async/wait-for #(= (+ 4 dps/max-slow-failures) (count @requests))
                                   "the last slow attempt is sent" {:signal requests$}))
            (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                         "the last slow attempt fails"))
            (await (async/settle))
            (t/is (= dps/max-slow-failures (count @cycles)) "no further cycle is armed")
            (t/is (nil? (get-in @store [:persistence :recovering])))
            (t/is (not (dps/save-retrying? (:persistence @store)))))))
       (fn [_ _]
         ;; The four backoff sends fail at once, the slow-cycle ones slowly
         (when (> (swap! calls inc) 4)
           (swap! clock + dps/slow-failure-ms))
         (rx/throw (ex-info "offline" {:type :offline})))))))

;; Scenario: the backoff is spent and the user leaves the workspace, which
;; stops the slow cycle, then opens a file again. Recovery sends the queue
;; once more instead of releasing it, and it saves. Proves: edits held by a
;; transport failure are never dropped by recovery.
(t/deftest ^:async recovery-resends-a-transport-failure-instead-of-releasing-it
  (let [calls  (atom 0)
        cycles (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (slow-cycle-timer cycles))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @cycles)) "the slow cycle is armed"))
            (ptk/emit! store (ptk/data-event :app.main.data.workspace/finalize-workspace))
            (ptk/emit! store (ptk/data-event :app.main.data.common/change-team-role))
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (empty? (get-in @store [:persistence :queue])))
                                         "recovery saves the held edit"))
            (t/is (= 5 (count @requests)))
            (t/is (apply = (sent-commits requests))
                  "recovery sends the same commit, not a released queue"))))
       (fn [_ _]
         (if (< (swap! calls inc) 5)
           (rx/throw (ex-info "offline" {:type :offline}))
           (rx/of (thp/save-response 0))))))))

;; Scenario: saves keep failing on a transport error, so the slow cycle
;; holds the edit, and the user is made a viewer; the role event comes again
;; while the user is still a viewer. Proves: the edit stays queued and the
;; leave warning stays on until edit rights return, instead of being dropped
;; while the canvas still shows it.
(t/deftest ^:async a-viewer-keeps-the-edit-held-by-the-slow-cycle
  (let [cycles (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (slow-cycle-timer cycles))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @cycles)) "the slow cycle is armed"))
            (ptk/emit! store
                       #(assoc-in % [:permissions :can-edit] false)
                       (ptk/data-event :app.main.data.common/change-team-role))
            (await (async/wait-for-store store #(= :save-permission-denied
                                                   (get-in @store [:persistence :error :code]))
                                         "the viewer cannot send the edit"))
            (ptk/emit! store (ptk/data-event :app.main.data.common/change-team-role))
            (await (async/settle))
            (t/is (= :error (get-in @store [:persistence :status])))
            (t/is (= 1 (count (get-in @store [:persistence :queue])))
                  "the edit stays queued while the user is a viewer")
            (t/is (= 4 (count @requests)) "a viewer sends nothing"))))
       (fn [_ _] (rx/throw (ex-info "offline" {:type :offline})))))))

;; Leaving the workspace tests.

;; Scenario: a save fails on a transport error and the user leaves the
;; workspace before the backoff fires. The pending retry stays silent, and
;; opening a file sends the held edit again. Proves: the backoff does not
;; run outside the workspace and resumes once a file is opened.
(t/deftest ^:async leaving-the-workspace-stops-the-backoff
  (let [calls  (atom 0)
        timers (atom [])]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [_]
                                   (let [timer-s (rx/subject)]
                                     (swap! timers conj timer-s)
                                     timer-s)))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @timers)) "the failure schedules a retry"))

            (ptk/emit! store (ptk/data-event :app.main.data.workspace/finalize-workspace))
            (await (async/wait-for-store store #(get-in @store [:persistence :suspended])
                                         "leaving the workspace suspends retries"))
            (rx/push! (first @timers) :tick)
            (await (async/settle))
            (t/is (= 1 (count @requests)) "the pending retry stays silent")
            (t/is (= :retrying (get-in @store [:persistence :status])))
            (t/is (= 1 (count (get-in @store [:persistence :queue]))))

            (ptk/emit! store (ptk/data-event :app.main.data.workspace/workspace-initialized))
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (empty? (get-in @store [:persistence :queue])))
                                         "opening a file saves the held edit"))
            (t/is (= 2 (count @requests)))
            (t/is (apply = (sent-commits requests))
                  "the same commit is sent again")
            (t/is (nil? (get-in @store [:persistence :suspended]))))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           (rx/throw (ex-info "offline" {:type :offline}))
           (rx/of (thp/save-response 0))))))))

;; Scenario: the user leaves the workspace while a save is in flight, and the
;; save then fails on a transport error. No backoff is scheduled, the online
;; event does not resend, and opening a file does. Proves: a failure that
;; lands outside the workspace waits for the user instead of retrying there.
(t/deftest ^:async a-failure-after-leaving-the-workspace-arms-no-retry
  (let [calls   (atom 0)
        timers  (atom [])
        first-s (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (fn [ms] (swap! timers conj ms) (rx/subject)))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for #(= 1 (count @requests)) "the edit is sent" {:signal requests$}))

            (ptk/emit! store (ptk/data-event :app.main.data.workspace/finalize-workspace))
            (await (async/wait-for-store store #(get-in @store [:persistence :suspended])
                                         "leaving the workspace suspends retries"))
            (rx/error! first-s (ex-info "offline" {:type :offline}))
            (await (async/wait-for-store store #(= :retrying (get-in @store [:persistence :status]))
                                         "the failure keeps the edit queued"))
            (await (async/settle))
            (t/is (empty? @timers) "no backoff is scheduled")

            (ptk/emit! store (#'dps/resume-on-online))
            (await (async/settle))
            (t/is (= 1 (count @requests)) "the online event does not resend")

            (ptk/emit! store (ptk/data-event :app.main.data.workspace/workspace-initialized))
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (empty? (get-in @store [:persistence :queue])))
                                         "opening a file saves the held edit"))
            (t/is (= 2 (count @requests))))))
       (fn [_ _]
         (if (= 1 (swap! calls inc))
           first-s
           (rx/of (thp/save-response 0))))))))

;; Scenario: the last backoff attempt is in flight when the user leaves the
;; workspace, and it fails. The queue halts without arming the slow cycle,
;; and opening a file sends it once more. Proves: the slow cycle never
;; starts outside the workspace.
(t/deftest ^:async a-spent-backoff-outside-the-workspace-arms-no-slow-cycle
  (let [calls  (atom 0)
        cycles (atom [])
        last-s (rx/subject)]
    (await
     (with-persistence
       (^:async fn [{:keys [file-id requests requests$ store]}]
         (await
          (mock/with-mocks*
            {rx/timer (mock/stub (slow-cycle-timer cycles))}
            (ptk/emit! store (local-commit file-id) ::dps/force-persist)
            (await (async/wait-for #(= 4 (count @requests)) "the last retry is sent" {:signal requests$}))

            (ptk/emit! store (ptk/data-event :app.main.data.workspace/finalize-workspace))
            (await (async/wait-for-store store #(get-in @store [:persistence :suspended])
                                         "leaving the workspace suspends retries"))
            (rx/error! last-s (ex-info "offline" {:type :offline}))
            (await (async/wait-for-store store #(= :error (get-in @store [:persistence :status]))
                                         "the spent backoff halts the queue"))
            (await (async/settle))
            (t/is (empty? @cycles) "no slow cycle is armed")
            (t/is (= 1 (count (get-in @store [:persistence :queue]))))

            (ptk/emit! store (ptk/data-event :app.main.data.workspace/workspace-initialized))
            (await (async/wait-for-store store #(and (= :saved (get-in @store [:persistence :status]))
                                                     (empty? (get-in @store [:persistence :queue])))
                                         "opening a file saves the held edit"))
            (t/is (= 5 (count @requests))))))
       (fn [_ _]
         (let [n (swap! calls inc)]
           (cond
             (< n 4) (rx/throw (ex-info "offline" {:type :offline}))
             (= n 4) last-s
             :else   (rx/of (thp/save-response 0)))))))))
