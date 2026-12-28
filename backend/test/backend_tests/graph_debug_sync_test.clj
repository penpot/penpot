;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.graph-debug-sync-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.data :as d]
   [app.common.features :as features]
   [app.common.files.migrations :as fmg]
   [app.common.files.revision-replay :as replay]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-revisions :as revisions]
   [app.graph.arrow :as arrow]
   [app.graph.debug :as debug]
   [app.graph.ladybug :as ladybug]
   [app.graph.sync :as sync]
   [app.rpc :as-alias rpc]
   [app.rpc.notifications :as notifications]
   [app.srepl.helpers :as helpers]
   [backend-tests.graph-sync-parity-test :as parity]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(def ^:private sessions @#'debug/sessions)
(def ^:private deliver-event #'debug/apply-file-change!)

(defn- get-session
  [profile-id]
  (get @sessions (str profile-id)))

(defn- get-file
  [id]
  (bfc/get-file th/*system* id :migrate? false :realize? true))

(defn- with-session
  [f]
  (let [profile (th/create-profile* 1)
        pid     (:id profile)
        file    (th/create-file* 1 {:profile-id pid :project-id (:default-project-id profile)})
        id      (:id file)]
    (try
      (db/update! th/*pool* :file {:has-media-trimmed true
                                   :modified-at (ct/inst "2025-01-01T00:00:00Z")} {:id id})
      (debug/load-session! th/*system* pid id)
      (f pid id (first (:pages (:data file))) (:conn (get-session pid)))
      (finally
        (debug/unload-session! pid)))))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- with-announcement
  "Wait for the actual subscription loop to publish its result, not for a
  clock interval. Fail immediately on a stale session."
  [pid revn f]
  (let [done (promise)]
    (add-watch sessions done
               (fn [_ _ _ current]
                 (let [session (get current (str pid))]
                   (when (or (= revn (get-in session [:index :revn]))
                             (get-in session [:meta :sync :stale]))
                     (deliver done true)))))
    (try
      (f)
      (t/is (true? (deref done 10000 false)) "expected an announcement on the real file bus")
      (let [status (debug/sync-status pid)]
        (t/is (not (get-in status [:sync :stale])) (pr-str (:sync status)))
        (t/is (= revn (:revn status) (:graph-revn status))))
      (finally
        (remove-watch sessions done)))))

(defn- assert-persisted
  [pid id]
  (let [file (get-file id)
        {:keys [conn index meta]} (get-session pid)]
    (t/is (= (:revn file) (:revn index) (:revn meta)))
    (t/is (= #{:stats} (set (keys (:projection meta)))))
    (t/is (= 0 (ladybug/query-scalar-on-connection! conn "MATCH (m:GraphMeta) RETURN m.source_revn;")))
    (arrow/with-allocator!
      (fn [allocator]
        (ladybug/with-connection! ":memory:"
          (fn [fresh]
            (let [cold (parity/load-graph! fresh allocator (:data file) file)]
              (t/is (= (sync/build-index file cold) index))
              (t/is (= {} (parity/diff (parity/snapshot conn) (parity/snapshot fresh)))))))))
    file))

(t/deftest component-clock-on-real-bus-comes-from-the-save
  (do
    (with-session
      (fn [pid id page-id conn]
        (let [cid   (uuid/next)
              main  (uuid/next)
              child (uuid/next)
              frame (cts/setup-shape {:id main :type :frame :name "Button"
                                      :parent-id uuid/zero :frame-id uuid/zero
                                      :main-instance true :component-root true
                                      :component-id cid :component-file id})
              save  (fn [revn changes]
                      ;; The subscription loop started outside the writer's clock binding.
                      (let [instant (ct/inst (+ 1700000000000 revn))]
                        (with-announcement
                          pid (inc revn)
                          #(binding [ct/*clock* (ct/fixed-clock instant)]
                             (let [out (th/command! {::th/type :update-file-v2 ::rpc/profile-id pid
                                                     :session-id (uuid/next) :id id :revn revn :vern 0
                                                     :features features/supported-features
                                                     :commits [(th/editor-commit changes revn)]})]
                               (t/is (= (inc revn) (-> out :result :written peek :revn))))))
                        (let [file (assert-persisted pid id)]
                          (t/is (= instant (get-in file [:data :components cid :modified-at])))
                          (t/is (identical? conn (:conn (get-session pid)))))))]
          (save 0 [{:type :add-obj :id main :page-id page-id :parent-id uuid/zero
                    :frame-id uuid/zero :obj frame}
                   (-> (th/add-rect-change page-id child)
                       (assoc :frame-id main :parent-id main)
                       (update :obj assoc :frame-id main :parent-id main))
                   {:type :add-component :id cid :name "Button" :path ""
                    :main-instance-id main :main-instance-page page-id}])
          (save 1 [{:type :mod-component :id cid :name "Submit"}])
          (save 2 [{:type :mod-obj :page-id page-id :id child
                    :operations [{:type :set :attr :name :val "Background"}]}]))))))

(t/deftest persisted-document-and-editor-effects-on-real-bus
  (do
    (with-session
      (fn [pid id page-id _]
        (let [initial  (get-file id)
              shape-id (uuid/next)
              changes  [(th/add-rect-change page-id shape-id)
                        {:type :mod-obj :page-id page-id :id shape-id
                         :operations [{:type :patch-applied-tokens :set {:fill "brand"}}]}]]
          (with-announcement
            pid 1
            #(let [out (th/command! {::th/type :update-file-v2 ::rpc/profile-id pid
                                     :session-id (uuid/next) :id id :revn 0 :vern 0
                                     :features features/supported-features
                                     :commits [(th/editor-commit changes)]})]
               (t/is (= 1 (-> out :result :written peek :revn)))))
          (let [saved (assert-persisted pid id)]
            (t/is (not= (:modified-at initial) (:modified-at saved)))
            (t/is (false? (:has-media-trimmed saved)))
            (with-announcement
              pid 2
              #(db/tx-run! th/*system* helpers/process-file! id
                           (fn [file _]
                             (-> file
                                 (update :migrations (fn [ms] (into (d/ordered-set) (reverse ms))))
                                 (assoc-in [:data :pages-index page-id :name] "Repaired")))))
            (let [repaired (assert-persisted pid id)]
              (t/is (= (:modified-at saved) (:modified-at repaired)))
              (t/is (= (reverse (:migrations saved)) (seq (:migrations repaired)))))))))))

(t/deftest migrating-save-delivers-both-document-revisions-in-order
  (do
    (with-session
      (fn [pid id page-id _]
        (let [migration "0031-migrate-stroke-width-token-attr"
              observed  (atom [])
              watch-id  (uuid/next)]
          (th/db-delete! :file-migration {:file-id id :name migration})
          ;; Load the previous reader's exact base before registering 0031.
          (with-redefs [fmg/available-migrations (disj fmg/available-migrations migration)]
            (debug/load-session! th/*system* pid id))
          (let [before (get-file id)]
            (t/is (zero? (:revn before)))
            (t/is (not (contains? (:migrations before) migration)))
            (add-watch sessions watch-id
                       (fn [_ _ old new]
                         (let [path [(str pid) :index :document]
                               doc  (get-in new path)]
                           (when (not= (:revn doc) (:revn (get-in old path)))
                             (swap! observed conj doc)))))
            (try
              (with-announcement
                pid 2
                #(let [changes [(th/add-rect-change page-id (uuid/next))]
                       out     (th/command! {::th/type :update-file-v2 ::rpc/profile-id pid
                                             :session-id (uuid/next) :id id :revn 0 :vern 0
                                             :features features/supported-features
                                             :commits [(th/editor-commit changes)]})]
                   (t/is (= [2] (mapv :revn (get-in out [:result :written]))))))
              (let [stored (assert-persisted pid id)]
                (t/is (= [1 2] (mapv :revn @observed)))
                (t/is (= [(:modified-at before) (:modified-at stored)] (mapv :modified-at @observed)))
                (t/is (= (vec (:migrations stored)) (:migrations (first @observed)))))
              (finally
                (remove-watch sessions watch-id)))))))))

(t/deftest persisted-version-and-features
  ;; An actual version bump currently invalidates instead of certifying
  ;; replay. Exercise the consumer with the internal supplement from a
  ;; controlled write, not a different version of the file read afterwards.
  (do
    (with-session
      (fn [pid id _ _]
        (let [before (get-file id)
              after  (-> before
                         (update :revn inc)
                         (update :version inc)
                         (assoc :features #{"components/v2"})
                         (assoc-in [:data :options :base-font-size] "18px"))]
          (t/is (not= (:features before) (:features after)))
          (with-announcement
            pid 1
            #(db/tx-run!
              th/*system*
              (fn [cfg]
                (fdata/with-tracked-pointers cfg
                  (let [written (bfc/update-file! cfg after)
                        attrs   (revisions/document-attrs (revisions/document-fields before) after written)]
                    (notifications/notify-change
                     cfg after {:type :file-change :file-id id :revn 1 :vern 0
                                :changes (replay/derive-resolved before after) :document-attrs attrs}
                     nil))))))
          (assert-persisted pid id))))))

(defn- event
  [id revn]
  {:type :file-change :file-id id :revn revn :vern 0 :changes []})

(defn- assert-stale
  [pid reason]
  (let [{:keys [revn graph-revn sync]} (debug/sync-status pid)]
    (t/is (= 0 revn graph-revn))
    (t/is (true? (:stale sync)))
    (t/is (= (name reason) (:error sync)))))

(t/deftest duplicate-gap-and-reload
  (with-session
    (fn [pid id _ conn]
      (deliver-event conn pid (event id 0))
      (t/is (nil? (:sync (debug/sync-status pid))))
      (deliver-event conn pid (event id 2))
      (deliver-event conn pid (event id 1))
      (assert-stale pid :revision-gap)
      (debug/load-session! th/*system* pid id)
      (deliver-event conn pid (event id 1))
      (t/is (zero? (:revn (debug/sync-status pid))))
      (deliver-event (:conn (get-session pid)) pid (event id 1))
      (t/is (= 1 (:revn (debug/sync-status pid)))))))

(t/deftest invalidation-requires-reload
  (with-session
    (fn [pid id _ conn]
      (deliver-event conn pid (assoc (event id 1) :type :file-invalidated))
      (assert-stale pid :file-invalidated))))

(t/deftest restore-requires-reload
  (with-session
    (fn [pid id _ conn]
      (deliver-event conn pid (assoc (event id 1) :type :file-restored :vern 42))
      (assert-stale pid :file-restored))))

(t/deftest different-epoch-requires-reload
  (with-session
    (fn [pid id _ conn]
      (deliver-event conn pid (assoc (event id 1) :vern 42))
      (assert-stale pid :different-epoch))))

(t/deftest an-unknown-change-requires-reload
  (with-session
    (fn [pid id _ conn]
      (deliver-event conn pid (assoc (event id 1) :changes [{:type :unknown}]))
      (assert-stale pid :incomplete-revision))))

(t/deftest a-resolved-change-does-not-need-an-announcement-marker
  (with-session
    (fn [pid id page-id conn]
      (deliver-event conn pid (assoc (event id 1) :changes
                                     [{:type :patch-entry :section :pages-index :id page-id
                                       :op :modify :set {:name "Renamed"}}]))
      (t/is (= 1 (:graph-revn (debug/sync-status pid)))))))

(t/deftest bind-failure-precedes-the-first-write
  (with-session
    (fn [pid id page-id conn]
      (let [original (ladybug/query-scalar-on-connection! conn "MATCH (p:Page) RETURN p.name;")
            prepare  ladybug/prepare-on-connection!
            change   {:type :mod-page :id page-id :name "Uncommitted"}]
        (with-redefs [ladybug/prepare-on-connection!
                      (fn [conn statement]
                        (prepare conn (if (.contains ^String statement ":Document")
                                        "MATCH (d:Document) SET d.no_such_column = 1;"
                                        statement)))]
          (deliver-event conn pid (assoc (event id 1) :changes [change])))
        (assert-stale pid :incomplete-revision)
        (t/is (= original (ladybug/query-scalar-on-connection! conn "MATCH (p:Page) RETURN p.name;")))))))

(t/deftest missing-shape-row-stops-before-writing-the-batch
  (with-session
    (fn [pid id page-id conn]
      (let [shape-id (uuid/next)
            original (ladybug/query-scalar-on-connection! conn "MATCH (p:Page) RETURN p.name;")
            changes  [{:type :mod-page :id page-id :name "Uncommitted"}
                      {:type :mod-obj :page-id page-id :id shape-id
                       :operations [{:type :set :attr :opacity :val 0}]}]]
        (deliver-event conn pid (assoc (event id 1) :changes [(th/add-rect-change page-id shape-id)]))
        (t/is (= 1 (:revn (debug/sync-status pid))))
        (ladybug/exec-on-connection! conn ["MATCH (n:Rectangle) DETACH DELETE n;"])
        (deliver-event conn pid (assoc (event id 2) :changes changes))
        (let [{:keys [revn graph-revn sync]} (debug/sync-status pid)]
          (t/is (= 1 revn graph-revn (ladybug/query-scalar-on-connection! conn "MATCH (d:Document) RETURN d.revision;")))
          (t/is (true? (:stale sync)))
          (t/is (= "incomplete-revision" (:error sync))))
        (t/is (= original (ladybug/query-scalar-on-connection! conn "MATCH (p:Page) RETURN p.name;")))))))

(t/deftest partial-engine-failure-does-not-advance-or-retry
  (with-session
    (fn [pid id page-id conn]
      (let [run    ladybug/execute-prepared!
            first? (atom true)
            change {:type :mod-page :id page-id :name "Partially written"}]
        (with-redefs [ladybug/execute-prepared!
                      (fn [& args]
                        (if (compare-and-set! first? true false)
                          (apply run args)
                          (throw (ex-info "engine fault" {}))))]
          (deliver-event conn pid (assoc (event id 1) :changes [change])))
        (t/is (= "Partially written" (ladybug/query-scalar-on-connection! conn "MATCH (p:Page) RETURN p.name;")))
        (deliver-event conn pid (event id 1))
        (assert-stale pid :incomplete-revision)
        (t/is (zero? (ladybug/query-scalar-on-connection! conn "MATCH (d:Document) RETURN d.revision;")))))))
