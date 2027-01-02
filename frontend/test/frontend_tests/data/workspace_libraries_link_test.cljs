;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns frontend-tests.data.workspace-libraries-link-test
  "The libraries a file links to while it is open, loaded after the
  workspace was."
  (:require
   [app.common.test-helpers.files :as cthf]
   [app.common.transit :as tr]
   [app.common.uuid :as uuid]
   [app.main.data.event :as ev]
   [app.main.data.notifications :as ntf]
   [app.main.data.persistence :as dps]
   [app.main.data.workspace :as dw]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.repo :as rp]
   [app.util.i18n :as i18n]
   [beicon.v2.core :as rx]
   [cljs.test :as t :include-macros true]
   [frontend-tests.helpers.async :as async]
   [frontend-tests.helpers.mock :as mock]
   [frontend-tests.helpers.state :as ths]
   [potok.v2.core :as ptk]))

(defn- library-cmd
  "An RPC mock for linking a library whose dependencies are `dependencies`."
  [dependencies]
  (let [linked (atom nil)]
    (mock/stub
     (fn [command params]
       (case command
         :link-file-to-library (do (reset! linked (:library-id params)) (rx/of dependencies))
         :get-file-libraries (rx/of (into [{:id @linked :is-indirect false}]
                                          (map #(hash-map :id % :is-indirect true))
                                          dependencies))
         :get-file (rx/of {:id (:id params) :name "Library" :data {}})
         :get-file-object-thumbnails (rx/of {})
         :get-library-usage (rx/of {}))))))

(defn- ^:async check-link-inventory-failure
  [response attempts]
  (let [file       (cthf/sample-file :file1)
        library    (uuid/next)
        dependency (uuid/next)
        color      (uuid/next)
        errors     (atom [])
        store      (ths/setup-store file {:libraries [{:id dependency :data {:colors {color {:id color :name "Local"}}}}]
                                          :on-error #(swap! errors conj %)})
        files      (:files @store)
        calls      (atom [])
        reads      (atom 0)
        events     (atom [])
        listener   (rx/subs! #(swap! events conj %) (ptk/input-stream store))]
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [cmd _]
                     (swap! calls conj cmd)
                     (case cmd
                       :link-file-to-library (rx/of [dependency])
                       :get-file-libraries (rp/with-retry #(do (swap! reads inc) (rp/handle-response response))
                                             {:base-delay-ms 0})
                       :get-library-usage (rx/of {:used-in 2}))))}
         (ptk/emit! store #(assoc-in % [:shared-files library :library-summary] {:tokens-count 1})
                    (dwl/link-file-to-library (:id file) library))
         (await (async/wait-for #(some (ptk/type? ::dwl/link-file-to-library-finished) @events)
                                "the confirmed link reports its inventory failure"))
         (await (async/settle))
         (t/is (= attempts @reads))
         (t/is (empty? @errors))
         (t/is (= files (:files @store)))
         (t/is (= :warning (get-in @store [:notification :level])))
         (t/is (= (i18n/tr "workspace.libraries.inventory-load-failed") (get-in @store [:notification :content])))
         (t/is (= 1 (count (filter (ptk/type? ::ntf/show) @events))))
         (t/is (= [:link-file-to-library :get-file-libraries :get-library-usage] @calls))
         (t/is (= ["link-file-to-library-tokens"]
                  (mapv #(get @% ::ev/name) (filter (ptk/type? ::ev/event) @events))))
         (t/is (= [[library (get-in @store [:workspace-library-link-confirmations library]) false]]
                  (mapv #(mapv @% [:library-id :confirmation-id :success])
                        (filter (ptk/type? ::dwl/link-file-to-library-finished) @events))))
         (ptk/emit! store (dw/select-single-asset dependency color :colors))
         (t/is (= #{color} (get-in @store [:workspace-assets :selected dependency :colors])))))
      (finally
        (rx/dispose! listener)
        (rx/dispose! store)))))

(t/deftest ^:async a-statement-timeout-after-linking-keeps-the-editor-open
  (await (check-link-inventory-failure {:status 504 :body {:type :server-error :code :statement-timeout}} 1)))

(t/deftest ^:async an-unavailable-inventory-after-linking-warns-once-after-retries
  (await (check-link-inventory-failure {:status 503} 4)))

(t/deftest ^:async linking-a-library-marks-it-direct-and-its-dependencies-indirect
  ;; Only the flags fetched when the workspace opens say how a library is
  ;; linked. The ones loaded after that must say it too: the Libraries
  ;; modal reads it to tell which libraries the user can disconnect.
  (let [file       (cthf/sample-file :file1)
        library    (uuid/next)
        dependency (uuid/next)
        store      (ths/setup-store file)]
    (await
     (mock/with-mocks*
       {rp/cmd! (library-cmd [dependency])}
       (ptk/emit! store (dwl/link-file-to-library (:id file) library))
       (await (async/wait-for
               #(every? (fn [id] (some? (get-in @store [:files id :library-of])))
                        [library dependency])
               "both libraries loaded"))
       (t/is (false? (get-in @store [:files library :is-indirect])))
       (t/is (true? (get-in @store [:files dependency :is-indirect])))))))

(defn- deferred-cmd
  "An RPC mock whose :get-file answers only when the test pushes the file
  to the subject it records in `gets`, so the test decides the order."
  [dependencies gets & [inventory-response]]
  (let [linked (atom #{})]
    (mock/stub
     (fn [command params]
       (case command
         :link-file-to-library (let [id (:library-id params)]
                                 (swap! linked conj id)
                                 (rx/of (get dependencies id)))
         :get-file-libraries (let [entries (into (mapv #(hash-map :id % :is-indirect false) @linked)
                                                 (comp (remove @linked)
                                                       (map #(hash-map :id % :is-indirect true)))
                                                 (into #{} (mapcat dependencies) @linked))]
                               (if inventory-response (inventory-response entries) (rx/of entries)))
         :get-file (let [subject  (rx/subject)
                         finished (atom false)]
                     (swap! gets conj {:id (:id params) :subject subject :finished finished})
                     (->> subject
                          (rx/observe-on :asap)
                          (rx/take 1)
                          (rx/finalize #(reset! finished true))))
         :get-file-object-thumbnails (rx/of {})
         :get-library-usage (rx/of {}))))))

(t/deftest ^:async a-library-loaded-twice-stays-direct
  ;; Link a (which uses c), then b (which uses a) before a has loaded: a is
  ;; requested twice, once because the user linked it and once because b
  ;; brings it in. The user's link has to win whichever answer lands last.
  (let [file    (cthf/sample-file :file1)
        a       (uuid/next)
        b       (uuid/next)
        c       (uuid/next)
        gets    (atom [])
        store   (ths/setup-store file)
        calls   (fn [id] (filterv #(= id (:id %)) @gets))
        answer  (fn [call]
                  (rx/push! (:subject call) {:id (:id call) :name "Library" :data {}}))]
    (await
     (mock/with-mocks*
       {rp/cmd! (deferred-cmd {a [c] b [a c]} gets)}
       (ptk/emit! store (dwl/link-file-to-library (:id file) a))
       (await (async/wait-for #(seq (calls a)) "a requested because it was linked"))
       (ptk/emit! store (dwl/link-file-to-library (:id file) b))
       (await (async/wait-for #(= 2 (count (calls a))) "a requested again through b"))
       (answer (second (calls a)))
       (await (async/wait-for-store store #(some? (get-in @store [:files a :data]))
                                    "the current read loads A"))
       (t/is (false? (get-in @store [:files a :is-indirect])))))))

(t/deftest ^:async a-replacement-read-cancels-the-previous-read-of-an-indirect-library
  (let [file    (cthf/sample-file :file1)
        source  (:id file)
        a       (uuid/next)
        b       (uuid/next)
        c       (uuid/next)
        gets    (atom [])
        errors  (atom [])
        lists   (atom 0)
        release (rx/subject)
        store   (ths/setup-store file {:on-error #(swap! errors conj %)})
        calls   #(filterv (fn [call] (= a (:id call))) @gets)]
    (ptk/emit! store #(assoc % :workspace-load-id (uuid/next)))
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (deferred-cmd {b [a] c [a]} gets
                                (fn [entries]
                                  (if (= 1 (swap! lists inc))
                                    (rx/of entries)
                                    (->> release (rx/take 1) (rx/map (constantly entries))))))}
         (ptk/emit! store (dwl/link-file-to-library source b))
         (await (async/wait-for #(= 2 (count @gets)) "B and its dependency A start loading"))
         (let [link-id (get-in @store [:files a :library-link-id])
               old     (first (calls))
               other   (first (filter #(= b (:id %)) @gets))]
           (ptk/emit! store (dwl/link-file-to-library source c))
           (await (async/wait-for #(= 2 @lists) "C confirms a possible route to A"))
           (t/is (not @(:finished old)) "a possible route alone does not cancel the read")
           (rx/push! release nil)
           (await (async/wait-for #(= 2 (count (calls))) "C starts a replacement read of A"))
           (t/is @(:finished old) "the old request is unsubscribed before it answers")
           (t/is (not @(:finished other)) "the read for B is unaffected")
           (rx/push! (:subject (second (calls))) {:id a :revn 2 :vern 0 :data {:name "Current assets"}})
           (await (async/wait-for-store store #(= "Current assets" (get-in @store [:files a :data :name]))
                                        "the replacement read installs A"))
           (rx/error! (:subject old) (ex-info "Obsolete read failed" {:type :server-error}))
           (await (async/settle))
           (let [library (get-in @store [:files a])]
             (t/is (= "Current assets" (get-in library [:data :name])))
             (t/is (= link-id (:library-link-id library)))
             (t/is (true? (:is-indirect library))))
           (t/is (empty? @errors)))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async a-queued-load-failure-cannot-affect-a-replacement-read
  (let [file    (cthf/sample-file :file1)
        source  (:id file)
        a       (uuid/next)
        load-id (uuid/next)
        link-id [load-id (uuid/next)]
        library {:id a :library-of source :library-link-id link-id
                 :is-indirect true :data {:name "Current assets"}}
        store   (ths/setup-store file {:libraries [library]})
        scope   {:library-consumer source :load-id load-id :library-link-id link-id
                 :library-load-order 1}
        failure (dwl/library-load-failed source library (ex-info "Obsolete load failed" {:type :server-error}) scope nil)]
    (try
      (ptk/emit! store #(assoc % :workspace-load-id load-id :workspace-library-load-orders {a 2})
                 failure)
      (await (async/settle))
      (t/is (= library (get-in @store [:files a])))
      (t/is (nil? (:notification @store)))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async a-direct-flag-from-another-file-does-not-carry-over
  ;; :files outlives a workspace, so a library can still be there as a
  ;; direct link of the file visited before. In this file it is only
  ;; brought in by b.
  (let [file    (cthf/sample-file :file1)
        other   (uuid/next)
        a       (uuid/next)
        b       (uuid/next)
        store   (ths/setup-store file {:libraries [{:id a
                                                    :library-of other
                                                    :is-indirect false}]})]
    (await
     (mock/with-mocks*
       {rp/cmd! (library-cmd [a])}
       (ptk/emit! store (dwl/link-file-to-library (:id file) b))
       (await (async/wait-for
               #(= (:id file) (get-in @store [:files a :library-of]))
               "a loaded for this file"))
       (t/is (true? (get-in @store [:files a :is-indirect])))
       (t/is (false? (get-in @store [:files b :is-indirect])))))))

(defn- ^:async check-overlapping-link-inventories
  [unlink-first?]
  (let [file    (cthf/sample-file :file1)
        source  (:id file)
        a       (uuid/next)
        b       (uuid/next)
        c       (uuid/next)
        load-id (uuid/next)
        removed (if unlink-first? c a)
        data    {:name "Installed"}
        synced  (js/Date. 1)
        store   (ths/setup-store file {:libraries [{:id a :library-of source :data data
                                                    :library-link-id [load-id a] :is-indirect false}
                                                   {:id c :library-of source :data data
                                                    :library-link-id [load-id c] :is-indirect false}]})
        old     (rx/subject)
        fresh   (rx/subject)
        listed  (atom 0)
        reads   (atom [])
        unlink  (dwl/unlink-file-from-library source removed)
        link    (dwl/link-file-to-library source b)]
    (ptk/emit! store #(assoc % :workspace-load-id load-id))
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [cmd params]
                     (case cmd
                       :unlink-file-from-library (rx/of nil)
                       :link-file-to-library (rx/of [a])
                       :get-file-libraries (rx/observe-on :asap (rx/take 1 (if (= 1 (swap! listed inc)) old fresh)))
                       :get-file (let [id (:id params)]
                                   (swap! reads conj id)
                                   (rx/of {:id id :data data}))
                       :get-file-object-thumbnails (rx/of {}))))}
         (ptk/emit! store (if unlink-first? unlink link))
         (await (async/wait-for #(= 1 @listed) "the first mutation starts its inventory"))
         (ptk/emit! store (if unlink-first? link unlink))
         (await (async/wait-for #(= 2 @listed) "the second mutation starts a newer inventory"))
         (let [linked [{:id b :is-indirect false} {:id a :is-indirect true :synced-at synced}]]
           (rx/push! fresh (if unlink-first? linked [{:id b :is-indirect false} {:id c :is-indirect false}]))
           (await (async/wait-for-store store #(if unlink-first?
                                                 (true? (get-in @store [:files a :is-indirect]))
                                                 (nil? (get-in @store [:files a])))
                                        "the newer inventory is applied"))
           (rx/push! old (if unlink-first? [] linked))
           (await (async/wait-for-store store #(and (nil? (get-in @store [:files removed]))
                                                    (some? (get-in @store [:files b :data])))
                                        "the late inventory still applies to unaffected dependencies"))
           (t/is (= [b] @reads))
           (when unlink-first?
             (t/is (= [data true synced]
                      ((juxt :data :is-indirect :synced-at) (get-in @store [:files a]))))))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async an-unrelated-unlink-cannot-remove-a-dependency-confirmed-by-a-newer-inventory
  (await (check-overlapping-link-inventories true)))

(t/deftest ^:async a-link-inventory-cannot-reinstall-a-dependency-removed-by-a-newer-unlink
  (await (check-overlapping-link-inventories false)))

(t/deftest ^:async linking-an-active-library-loads-its-deleted-dependency-through-the-source
  (let [file       (cthf/sample-file :file1)
        source     (:id file)
        library    (uuid/next)
        dependency (uuid/next)
        marked     (js/Date.)
        calls      (atom [])
        store      (ths/setup-store file)]
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! calls conj [command params])
                   (case command
                     :link-file-to-library (rx/of [dependency])
                     :get-file-libraries (rx/of [{:id library :is-indirect false}
                                                 {:id dependency :is-indirect true :deleted-at marked}])
                     :get-file (rx/of {:id (:id params) :data {}})
                     :get-linked-library (rx/of {:id (:library-id params) :deleted-at marked :data {}})
                     :get-file-object-thumbnails (rx/of {})
                     :get-library-usage (rx/of {}))))}
       (ptk/emit! store (dwl/link-file-to-library source library))
       (await (async/wait-for #(some? (get-in @store [:files dependency :data])) "dependency loaded"))
       (t/is (true? (get-in @store [:files dependency :is-indirect])))
       (t/is (= 1 (count (filter #(= :get-file-libraries (first %)) @calls))))
       (t/is (= [[source dependency]]
                (into [] (comp (filter #(= :get-linked-library (first %)))
                               (map (comp (juxt :file-id :library-id) second)))
                      @calls)))
       (t/is (= [library]
                (into [] (comp (filter #(= :get-file-object-thumbnails (first %)))
                               (map (comp :file-id second)))
                      @calls)))))))

(t/deftest ^:async linking-recovers-a-marked-library-that-was-restored-before-the-scoped-read
  (let [file      (cthf/sample-file :file1)
        source    (:id file)
        library   (uuid/next)
        load-id   (uuid/next)
        link-id   [load-id (uuid/next)]
        direct    (rx/subject)
        scoped    (rx/subject)
        synced    (js/Date.)
        lists     (atom 0)
        calls     (atom [])
        store     (ths/setup-store file
                                   {:libraries [{:id library :library-of source :library-link-id link-id
                                                 :is-indirect false :revn 3 :vern 1
                                                 :data {:name "Local library"}}]})]
    (ptk/emit! store #(assoc % :workspace-load-id load-id))
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (swap! calls conj [command params])
                   (case command
                     :link-file-to-library (rx/of [])
                     :get-file-libraries (rx/of [(cond-> {:id library :is-indirect false :revn 2 :vern 1}
                                                   (= 2 (swap! lists inc))
                                                   (assoc :synced-at synced :deleted-at (js/Date.)))])
                     :get-file (rx/observe-on :async (rx/take 1 direct))
                     :get-linked-library (rx/observe-on :async (rx/take 1 scoped))
                     :get-file-object-thumbnails (rx/of {})
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (ptk/emit! store (dwl/link-file-to-library source library))
       (rx/error! direct (ex-info "Library unavailable" {:type :not-found}))
       (await (async/wait-for #(some (fn [[command]] (= :get-linked-library command)) @calls)
                              "the link retries through its consumer"))
       (rx/push! scoped {:id library :revn 3 :vern 1 :deleted-at nil :data {:name "Same server revision"}})
       (await (async/wait-for-store store #(= synced (get-in @store [:files library :synced-at]))
                                    "the retry reconciles the link metadata"))
       (let [linked (get-in @store [:files library])]
         (t/is (= link-id (:library-link-id linked)))
         (t/is (nil? (:deleted-at linked)))
         (t/is (false? (:is-indirect linked)))
         (t/is (= "Local library" (get-in linked [:data :name]))))
       (t/is (= [[:get-linked-library {:file-id source :library-id library :features (:features @store)}]]
                (filterv #(= :get-linked-library (first %)) @calls)))
       (t/is (= 2 @lists))
       (t/is (= 1 (count (filter #(= :get-file-object-thumbnails (first %)) @calls))))))))

(defn- ^:async check-library-load-recovery-with-restore
  [concurrent-sync?]
  (let [file       (cthf/sample-file :file1)
        source     (:id file)
        library    (uuid/next)
        load-id    (uuid/next)
        direct     (rx/subject)
        scoped     (vec (repeatedly 3 rx/subject))
        page       (uuid/next)
        fragment   (uuid/next)
        fetched    (atom [])
        synced     (js/Date. 1)
        local-sync (js/Date. 2)
        marked     (js/Date.)
        listed     (atom 0)
        reads      (atom [])
        store      (ths/setup-store file)
        result     (fn [revn vern deleted-at name]
                     {:id library :revn revn :vern vern :deleted-at deleted-at
                      :data {:name name :pages-index {page (tr/->Pointer fragment {})}}})]
    (ptk/emit! store #(assoc % :workspace-load-id load-id))
    (await
     (mock/with-mocks*
       {rp/cmd! (mock/stub
                 (fn [command params]
                   (case command
                     :link-file-to-library (rx/of [])
                     :get-file-libraries (rx/of [(cond-> {:id library :is-indirect false}
                                                   (= 2 (swap! listed inc))
                                                   (assoc :synced-at synced :is-indirect true :deleted-at marked))])
                     :get-file (do (swap! reads conj [command params])
                                   (rx/observe-on :async (rx/take 1 direct)))
                     :get-linked-library (let [index (- (count (swap! reads conj [command params])) 2)]
                                           (rx/observe-on :async (rx/take 1 (nth scoped index))))
                     :get-linked-library-fragment (do (swap! fetched conj params)
                                                      (rx/of {:data {:id page :objects {}}}))
                     :get-file-object-thumbnails (rx/of {})
                     (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
       (ptk/emit! store (dwl/link-file-to-library source library))
       (ptk/emit! store (dps/reconcile-restored-library {:file-id library :revn 4 :vern 1}))
       (rx/error! direct (ex-info "Library unavailable" {:type :not-found}))
       (await (async/wait-for #(= 2 (count @reads)) "the scoped retry starts"))
       (rx/push! (nth scoped 0) (result 2 0 marked "Before restore"))
       (await (async/wait-for #(= 3 (count @reads)) "the pending restore asks for its own read"))
       (t/is (nil? (get-in @store [:files library :data])))
       (when concurrent-sync?
         (ptk/emit! store #(assoc-in % [:files library :synced-at] local-sync)))
       (ptk/emit! store (dps/reconcile-restored-library {:file-id library :revn 5 :vern 1}))
       (rx/push! (nth scoped 1) (result 4 1 marked "Below the raised minimum"))
       (await (async/wait-for #(= 4 (count @reads)) "the higher revision minimum requires another read"))
       (t/is (nil? (get-in @store [:files library :data])))
       (t/is (= [:get-file :get-linked-library :get-linked-library :get-linked-library] (mapv first @reads)))
       (t/is (= (vec (repeat 3 [source library]))
                (mapv (comp (juxt :file-id :library-id) second) (rest @reads))))
       (rx/push! (nth scoped 2) (result 5 1 nil "Restored version"))
       (await (async/wait-for-store store #(= "Restored version" (get-in @store [:files library :data :name]))
                                    "only the restored version installs"))
       (t/is (= (vec (repeat 3 {:file-id source :library-id library :fragment-id fragment})) @fetched))
       (t/is (= {:vern 1 :revn 5 :synced-at (if concurrent-sync? local-sync synced)
                 :is-indirect true :deleted-at nil}
                (select-keys (get-in @store [:files library]) [:vern :revn :synced-at :is-indirect :deleted-at])))))))

(t/deftest ^:async library-load-recovery-does-not-install-below-a-pending-restore
  (await (check-library-load-recovery-with-restore false)))

(t/deftest ^:async a-restore-retry-keeps-a-concurrently-updated-sync-date
  (await (check-library-load-recovery-with-restore true)))

(defn- ^:async check-recovery-after-relink
  [in-flight]
  (let [file      (cthf/sample-file :file1)
        source    (:id file)
        library   (uuid/next)
        load-id   (uuid/next)
        direct    (rx/subject)
        refresh   (rx/subject)
        scoped    (rx/subject)
        restoring (rx/subject)
        relink    (rx/subject)
        restore?  (contains? #{:restore-before-load :restore-after-load} in-flight)
        new-file  {:id library :revn (if restore? 4 2) :vern (if restore? 1 0) :data {:name "Relinked"}}
        active    [{:id library :is-indirect false}]
        marked    [(assoc (first active) :synced-at (js/Date.) :deleted-at (js/Date.))]
        lists     (atom 0)
        gets      (atom 0)
        scoped-n  (atom 0)
        store     (ths/setup-store file)]
    (ptk/emit! store #(assoc % :workspace-load-id load-id))
    (try
      (await
       (mock/with-mocks*
         {rp/cmd! (mock/stub
                   (fn [command _]
                     (case command
                       :link-file-to-library (rx/of [])
                       :get-file-libraries (case (swap! lists inc)
                                             1 (rx/of active)
                                             2 (if (= :inventory in-flight)
                                                 (rx/observe-on :async (rx/take 1 refresh))
                                                 (rx/of marked))
                                             3 (rx/observe-on :async (rx/take 1 relink))
                                             (rx/throw (ex-info "Unexpected inventory" {})))
                       :get-file (if (= 1 (swap! gets inc))
                                   (rx/observe-on :async (rx/take 1 direct))
                                   (rx/of new-file))
                       :get-linked-library (let [response (if (= 1 (swap! scoped-n inc)) scoped restoring)]
                                             (rx/observe-on :async (rx/take 1 response)))
                       :get-file-object-thumbnails (rx/of {})
                       (rx/throw (ex-info "Unexpected RPC" {:command command})))))}
         (ptk/emit! store (dwl/link-file-to-library source library))
         (when restore?
           (ptk/emit! store (dps/reconcile-restored-library {:file-id library :revn 4 :vern 1})))
         (rx/error! direct (ex-info "Library unavailable" {:type :not-found}))
         (await (async/wait-for #(if (= :inventory in-flight) (= 2 @lists) (= 1 @scoped-n))
                                "the old link's recovery is in flight"))
         (when restore?
           (rx/push! scoped {:id library :revn 2 :vern 0 :deleted-at (:deleted-at (first marked))
                             :data {:name "Before restore"}})
           (await (async/wait-for #(= 2 @scoped-n) "the old link's extra restore read is in flight")))
         (let [link-id (get-in @store [:files library :library-link-id])]
           (ptk/emit! store (dwl/link-file-to-library source library))
           (await (async/wait-for #(= 3 @lists) "the newer link is confirmed before its inventory returns"))
           (t/is (= link-id (get-in @store [:files library :library-link-id])))
           (when (= :restore-after-load in-flight)
             (rx/push! relink active)
             (await (async/wait-for-store store #(= "Relinked" (get-in @store [:files library :data :name]))
                                          "a valid restore payload from the new link is not blocked by the old read")))
           (case in-flight
             :inventory (rx/push! refresh marked)
             :payload
             ;; Deliberately higher so the old response cannot be refused by the revision check alone.
             (rx/push! scoped {:id library :revn 3 :vern 0 :deleted-at (:deleted-at (first marked))
                               :data {:name "Old link"}})
             (rx/push! restoring {:id library :revn 5 :vern 1 :deleted-at (:deleted-at (first marked))
                                  :data {:name "Old link"}}))
           (await (async/settle))
           (t/is (= (cond restore? 2 (= :inventory in-flight) 0 :else 1) @scoped-n))
           (t/is (nil? (get-in @store [:files library :deleted-at])))
           (t/is (nil? (get-in @store [:files library :synced-at])))
           (when (not= :restore-after-load in-flight)
             (t/is (nil? (get-in @store [:files library :data])))
             (rx/push! relink active)
             (await (async/wait-for-store store #(= "Relinked" (get-in @store [:files library :data :name]))
                                          "the newer link installs its payload")))
           (let [loaded (get-in @store [:files library])]
             (t/is (= [(:revn new-file) (:vern new-file) (get-in new-file [:data :name])]
                      [(:revn loaded) (:vern loaded) (get-in loaded [:data :name])])))
           (t/is (= link-id (get-in @store [:files library :library-link-id]))))))
      (finally
        (rx/dispose! store)))))

(t/deftest ^:async relinking-invalidates-an-older-inventory-before-starting-the-retry
  (await (check-recovery-after-relink :inventory)))

(t/deftest ^:async relinking-invalidates-an-older-retried-payload-with-the-same-link-id
  (await (check-recovery-after-relink :payload)))

(t/deftest ^:async relinking-discards-an-old-secondary-restore-response-before-the-new-library-loads
  (await (check-recovery-after-relink :restore-before-load)))

(t/deftest ^:async relinking-installs-a-valid-new-restore-while-the-old-secondary-read-is-pending
  (await (check-recovery-after-relink :restore-after-load)))
