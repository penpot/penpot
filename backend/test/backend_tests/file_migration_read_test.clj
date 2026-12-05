;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-migration-read-test
  "Persisting the migrations applied on read is an optimization of the read:
  the read already returns migrated data, so the write must never overwrite a
  row written after that read, and it must keep a single decoded copy of the
  file in the heap."
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.migrations :as fmg]
   [app.common.time :as ct]
   [app.common.types.page :as ctp]
   [app.common.types.pages-list :as ctpl]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-change-refs :as refs]
   [app.features.file-migrations :as fmigr]
   [app.features.file-snapshots :as fsnap]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.loggers.audit.consumers :as consumers]
   [app.loggers.audit.consumers.file-change :as file-change-consumer]
   [app.rpc :as-alias rpc]
   [app.rpc.cond :as cond]
   [app.util.objects-map :as omap]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private migration-name
  "0031-migrate-stroke-width-token-attr")

(def ^:private submit-audit audit/submit)

(defn- create-file!
  []
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)
                                    :is-shared false})]
    {:profile-id (:id profile)
     :file-id    (:id file)
     :page-id    (first (:pages (:data (bfc/get-file th/*system* (:id file)))))}))

(defn- force-migration!
  "Make the next read see a pending migration, the way the snapshot tests do:
  the version matches, so only a missing row triggers the migration."
  [file-id]
  (th/db-delete! :file-migration
                 {:file-id file-id
                  :name migration-name}))

(defn- file-data-row
  [file-id]
  (th/db-get :file-data {:file-id file-id :id file-id}))

(defn- get-fragment-id
  [file-id page-id]
  (-> (bfc/get-file th/*system* file-id :migrate? false)
      (get-in [:data :pages-index page-id])
      (pmap/get-id)))

(defn- prepare-legacy-page
  [{:keys [file-id page-id]}]
  (let [shape-id (uuid/next)
        shape    (-> (th/add-rect-change page-id shape-id)
                     :obj
                     (assoc :applied-tokens {:stroke-width "stroke.sizing"}))
        path     [:data :pages-index page-id :objects]
        other    (ctp/make-empty-page {:name "Unchanged page"})]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file (bfc/get-file cfg file-id :lock-for-update? true :realize? true)]
                    (bfc/update-file! cfg (-> file
                                              (assoc :modified-at (ct/in-past "72h"))
                                              (update :data ctpl/add-page other)
                                              (assoc-in (conj path shape-id) shape)
                                              (update-in (conj path uuid/zero :shapes) conj shape-id))))))
    ;; Finish earlier maintenance before making the migration pending.
    (th/run-task! :file-fragments-gc {:file-id file-id})
    (th/run-task! :objects-gc)
    {:shape-id shape-id :unchanged-page-id (:id other)}))

(defn- get-file-params
  [{:keys [profile-id file-id]}]
  {::th/type :get-file
   ::rpc/profile-id profile-id
   :id file-id
   :features cfeat/supported-features})

(defn- get-read-events
  []
  (mapv consumers/decode-row (th/db-query :audit-log {:name "get-file"})))

(defn- consume-file-events
  []
  (consumers/run-pass th/*system* file-change-consumer/consumer))

(defn- get-pending-check
  [file-id]
  (th/db-get :file-fragment-gc-pending {:file-id file-id}))

(defn- assert-no-fragment-check
  [file-id]
  (consume-file-events)
  (t/is (nil? (get-pending-check file-id)))
  (t/is (nil? (th/db-get :job {:name "file-fragments-gc" :label (str file-id)}))))

(defn- finish-fragment-check
  [file-id]
  (let [{:keys [id scheduled-at]} (th/db-get :job {:name "file-fragments-gc"
                                                   :label (str file-id)
                                                   :status "new"})]
    (when id
      (t/is (= 1 (jobs/claim th/*system* id scheduled-at)))
      (let [result (th/run-task! :file-fragments-gc {:file-id file-id})]
        (t/is (= 1 (jobs/complete th/*system* :job-id id :result result)))
        result))))

(t/deftest a-migrating-get-file-releases-its-old-fragment-without-a-save
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map :file-read-migration-gc-audit)
    [audit/submit submit-audit]
    (let [{:keys [file-id page-id] :as file}      (create-file!)
          {:keys [shape-id unchanged-page-id]} (prepare-legacy-page file)
          old-id                              (get-fragment-id file-id page-id)
          unchanged-id                        (get-fragment-id file-id unchanged-page-id)
          modified                            (:modified-at (th/db-get :file {:id file-id}))]
      (t/is (some? (th/db-get :file-data {:file-id file-id :id old-id})))
      (t/is (nil? (get-pending-check file-id)))
      (force-migration! file-id)

      (let [{:keys [result error]} (th/command! (get-file-params file))
            new-id (get-fragment-id file-id page-id)
            shape  (-> (bfc/get-file th/*system* file-id :migrate? false :realize? true)
                       (get-in [:data :pages-index page-id :objects shape-id]))]
        (t/is (nil? error))
        (t/is (= new-id (pmap/get-id (get-in result [:data :pages-index page-id]))))
        (t/is (= unchanged-id (pmap/get-id (get-in result [:data :pages-index unchanged-page-id]))))
        (t/is (not= old-id new-id))
        (t/is (= "stroke.sizing" (get-in shape [:applied-tokens :stroke-width-top])))
        (t/is (= modified (:modified-at (th/db-get :file {:id file-id}))))
        (t/is (not (contains? result :fragment-gc-needed)))
        (t/is (not (contains? result ::bfc/fragment-gc-needed)))
        (t/is (= [true] (mapv #(get-in % [:context :fragment-gc-needed]) (get-read-events))))

        (consume-file-events)
        (t/is (some? (get-pending-check file-id)))
        (t/is (= 1 (:marked (finish-fragment-check file-id))))
        (th/run-task! :objects-gc)
        (t/is (nil? (th/db-get :file-data {:file-id file-id :id old-id} {::db/remove-deleted false})))
        (t/is (some? (th/db-get :file-data {:file-id file-id :id new-id})))
        (t/is (some? (th/db-get :file-data {:file-id file-id :id unchanged-id})))
        (t/is (nil? (get-pending-check file-id)))))))

(t/deftest a-realized-get-file-keeps-the-audit-signal-and-snapshot-fragments
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map :file-read-migration-gc-audit)
    [audit/submit submit-audit]
    (let [{:keys [file-id page-id profile-id] :as file} (create-file!)
          {:keys [unchanged-page-id]} (prepare-legacy-page file)
          old-id  (get-fragment-id file-id page-id)
          snap-id (:id (db/tx-run! th/*system*
                                   (fn [cfg]
                                     (fsnap/create! cfg (bfc/get-file cfg file-id :lock-for-update? true)
                                                    {:profile-id profile-id :created-by "user"}))))]
      (db/run! th/*system* refs/index-change file-id snap-id)
      (force-migration! file-id)
      (let [{:keys [result error]} (th/command! (update (get-file-params file) :features disj "fdata/pointer-map"))]
        (t/is (nil? error))
        (t/is (map? (get-in result [:data :pages-index unchanged-page-id])))
        (t/is (not (pmap/pointer-map? (get-in result [:data :pages-index unchanged-page-id]))))
        (t/is (= [true] (mapv #(get-in % [:context :fragment-gc-needed]) (get-read-events)))))
      (consume-file-events)
      (t/is (= 0 (:marked (finish-fragment-check file-id))))
      (th/run-task! :objects-gc)
      (t/is (some? (th/db-get :file-data {:file-id file-id :id old-id})))
      (t/is (some? (fsnap/get-snapshot th/*system* file-id snap-id)))
      (t/is (nil? (get-pending-check file-id))))))

(t/deftest a-migrating-read-does-not-return-a-pointer-that-its-own-gc-removes
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map :file-read-migration-gc-audit)
    [audit/submit submit-audit]
    (let [{:keys [file-id page-id profile-id] :as file} (create-file!)]
      ;; As in the objects-map feature flip, an unloaded page can still have
      ;; plain objects after the file starts using objects-map.
      (db/tx-run! th/*system*
                  (fn [cfg]
                    (fdata/with-tracked-pointers cfg
                      (let [file (bfc/get-file cfg file-id :lock-for-update? true)]
                        (bfc/update-file! cfg (fdata/disable-objects-map file)
                                          :modified-at (ct/in-past "72h"))))))
      (th/db-exec-one! ["UPDATE file SET features = array_append(features, 'fdata/objects-map') WHERE id = ?"
                        file-id])
      (th/run-task! :file-fragments-gc {:file-id file-id})
      (th/run-task! :objects-gc)
      (let [old-id (get-fragment-id file-id page-id)
            params {::th/type :get-file-fragment
                    ::rpc/profile-id profile-id
                    :file-id file-id}
            before (th/command! (assoc params :fragment-id old-id))]
        (t/is (th/success? before))
        (t/is (not (omap/objects-map? (get-in before [:result :data :objects]))))
        ;; This migration does not change the page. Only encoding replaces its pointer.
        (force-migration! file-id)
        (let [{:keys [error result]} (th/command! (get-file-params file))
              pointer (get-in result [:data :pages-index page-id])
              new-id  (get-fragment-id file-id page-id)]
          (t/is (nil? error))
          (t/is (not= old-id new-id))
          (t/is (= [true] (mapv #(get-in % [:context :fragment-gc-needed]) (get-read-events))))
          (consume-file-events)
          (t/is (= 1 (:marked (finish-fragment-check file-id))))
          (th/run-task! :objects-gc)
          (t/is (nil? (th/db-get :file-data {:file-id file-id :id old-id} {::db/remove-deleted false})))
          (t/is (= new-id (pmap/get-id pointer)))
          (let [fragment (th/command! (assoc params :fragment-id (pmap/get-id pointer)))]
            (t/is (th/success? fragment))
            (t/is (= page-id (get-in fragment [:result :data :id])))
            (t/is (= (get-in before [:result :data :name])
                     (get-in fragment [:result :data :name])))))))))

(t/deftest a-persisted-migration-that-keeps-all-fragments-does-not-signal-gc
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map :file-read-migration-gc-audit)
    [audit/submit submit-audit]
    (let [{:keys [file-id page-id] :as file} (create-file!)
          fragment-id (get-fragment-id file-id page-id)]
      (force-migration! file-id)
      (t/is (th/success? (th/command! (get-file-params file))))
      (t/is (some? (th/db-get :file-migration {:file-id file-id :name migration-name})))
      (t/is (= fragment-id (get-fragment-id file-id page-id)))
      (t/is (= [nil] (mapv #(get-in % [:context :fragment-gc-needed]) (get-read-events))))
      (assert-no-fragment-check file-id))))

(t/deftest a-read-only-get-file-does-not-signal-fragment-gc
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map :file-read-migration-gc-audit)
    [audit/submit submit-audit]
    (let [{:keys [file-id page-id] :as file} (create-file!)
          {:keys [shape-id]} (prepare-legacy-page file)
          old-id   (get-fragment-id file-id page-id)
          get-file bfc/get-file]
      (force-migration! file-id)
      (with-redefs [bfc/get-file (fn [cfg id & opts]
                                   (get-file cfg id (assoc (apply hash-map opts) :read-only? true)))]
        (let [{:keys [result error]} (th/command! (get-file-params file))]
          (t/is (nil? error))
          (t/is (= "stroke.sizing" (get-in result [:data :pages-index page-id :objects shape-id
                                                   :applied-tokens :stroke-width-top])))))
      (t/is (nil? (th/db-get :file-migration {:file-id file-id :name migration-name})))
      (t/is (= old-id (get-fragment-id file-id page-id)))
      (t/is (= [nil] (mapv #(get-in % [:context :fragment-gc-needed]) (get-read-events))))
      (assert-no-fragment-check file-id))))

(t/deftest client-fields-cannot-turn-an-ordinary-read-into-a-fragment-gc-signal
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map :file-read-migration-gc-audit)
    [audit/submit submit-audit]
    (let [{:keys [file-id] :as file} (create-file!)
          params (with-meta (assoc (get-file-params file)
                                   :fragment-gc-needed true
                                   :context {:fragment-gc-needed true})
                   {:app.http/request (assoc (th/make-dummy-request) :params
                                             {::audit/context {:fragment-gc-needed true}})})]
      (t/is (th/success? (th/command! params)))
      (let [[event :as events] (get-read-events)]
        (t/is (= 1 (count events)))
        (t/is (= true (get-in event [:props :fragment-gc-needed])))
        (t/is (nil? (get-in event [:context :fragment-gc-needed]))))
      (assert-no-fragment-check file-id))))

(t/deftest a-not-modified-response-does-not-signal-fragment-gc
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map :file-read-migration-gc-audit)
    [audit/submit submit-audit]
    (binding [cond/*enabled* true]
      (let [{:keys [file-id] :as file} (create-file!)
            _      (prepare-legacy-page file)
            params (get-file-params file)
            etag   (-> (th/command! params) :result meta :app.http/headers (get "etag"))]
        (t/is (string? etag))
        (force-migration! file-id)
        (let [{:keys [error result]} (th/command! (assoc params ::cond/key etag :fragment-gc-needed true))]
          (t/is (nil? error))
          (t/is (= 304 (:yetti.response/status (result nil)))))
        (t/is (nil? (th/db-get :file-migration {:file-id file-id :name migration-name})))
        (t/is (every? #(nil? (get-in % [:context :fragment-gc-needed])) (get-read-events)))
        (assert-no-fragment-check file-id)))))

(t/deftest disabling-the-producer-does-not-disable-read-migrations
  (th/with-audit-config (-> cf/flags
                            (conj :feature-fdata-pointer-map)
                            (disj :file-read-migration-gc-audit))
    [audit/submit submit-audit]
    (let [{:keys [file-id page-id] :as file} (create-file!)]
      (prepare-legacy-page file)
      (let [old-id (get-fragment-id file-id page-id)]
        (force-migration! file-id)
        (t/is (th/success? (th/command! (get-file-params file))))
        (t/is (not= old-id (get-fragment-id file-id page-id))))
      (t/is (= [nil] (mapv #(get-in % [:context :fragment-gc-needed]) (get-read-events))))
      (assert-no-fragment-check file-id))))

(t/deftest audit-failure-does-not-roll-back-a-persisted-read-migration
  (th/with-audit-config (conj cf/flags :feature-fdata-pointer-map :file-read-migration-gc-audit)
    [audit/submit submit-audit]
    (let [{:keys [file-id page-id] :as file} (create-file!)]
      (prepare-legacy-page file)
      (let [old-id (get-fragment-id file-id page-id)]
        (force-migration! file-id)
        (with-redefs [audit/submit (fn [_ _]
                                     (throw (ex-info "could not record the event" {})))]
          (t/is (some? (:error (th/command! (get-file-params file))))))
        (t/is (not= old-id (get-fragment-id file-id page-id)))
        (t/is (some? (th/db-get :file-migration {:file-id file-id :name migration-name})))
        ;; The next read no longer migrates, so it cannot replay the lost signal.
        (t/is (th/success? (th/command! (get-file-params file))))
        (t/is (= [nil] (mapv #(get-in % [:context :fragment-gc-needed]) (get-read-events))))
        (assert-no-fragment-check file-id)))))

(defn- storage-object
  [id]
  (th/db-get :storage-object {:id id} {::db/remove-deleted false}))

(defn- save!
  "Run a real save request so the test exercises the same write path a client
  takes, not a hand-built row."
  [profile-id file-id revn changes]
  (th/command! {::th/type :update-file
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/random)
                :revn revn
                :vern 0
                :features (cfeat/get-enabled-features cf/flags)
                :changes changes}))

(t/deftest migrate-on-read-does-not-overwrite-a-concurrent-save
  ;; A save commits after the read that saw the pending migration. The read
  ;; must decide again on the map it takes under the `file` row lock, so it
  ;; writes nothing: the save survives, `revn` never goes back (a client whose
  ;; revn is higher than the stored one cannot save again) and the object the
  ;; save left stays referenced instead of becoming a frozen orphan.
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [profile-id file-id page-id]} (create-file!)
          shape-id   (uuid/random)
          fired?     (atom false)
          replaced   (atom nil)
          saved-at   (atom nil)
          saved-revn (atom nil)]

      (force-migration! file-id)

      (with-redefs [db/get-with-sql
                    (let [orig db/get-with-sql]
                      (fn [conn [sql id :as query] & opts]
                        (let [result (apply orig conn query opts)]
                          (when (and (= sql bfc/sql:get-file)
                                     (= id file-id)
                                     (compare-and-set! fired? false true))
                            ;; The save commits once the read has already
                            ;; seen the pending migration. It applies the
                            ;; migration on its own and records it.
                            (let [out (save! profile-id file-id 0
                                             [(th/add-rect-change page-id shape-id)])]
                              (t/is (nil? (:error out))))

                            (let [row (file-data-row file-id)]
                              (reset! replaced (:storage-object-id row))
                              (reset! saved-revn (:revn (th/db-get :file {:id file-id})))
                              (reset! saved-at (:modified-at (th/db-get :file {:id file-id}))))

                            ;; Freeze the object the save left, as the storage
                            ;; GC would if it saw it before a stale write
                            ;; replaced the row again: a write that does not
                            ;; touch it leaks the blob forever.
                            (th/db-update! :storage-object
                                           {:touched-at nil}
                                           {:id @replaced}))
                          result)))]

        (let [returned  (db/tx-run! th/*system*
                                    (fn [cfg] (bfc/get-file cfg file-id)))
              row       (th/db-get :file {:id file-id})
              persisted (db/tx-run! th/*system*
                                    (fn [cfg] (bfc/get-file cfg file-id
                                                            :migrate? false
                                                            :realize? true)))]

          (t/testing "the save survives the read"
            (t/is (= @saved-revn (:revn returned)))
            (t/is (= @saved-revn (:revn row)))
            (t/is (= @saved-at (:modified-at row)))
            (t/is (some? (get-in persisted [:data :pages-index page-id :objects shape-id]))))

          (t/testing "the read writes nothing and the file ends migrated"
            (t/is (not (fmg/need-migration? returned)))
            (t/is (= @replaced (:storage-object-id (file-data-row file-id))))
            (t/is (seq (th/db-query :file-migration
                                    {:file-id file-id
                                     :name migration-name}))))

          (t/testing "the next save of the same client does not conflict"
            (let [out (save! profile-id file-id @saved-revn
                             [(th/add-rect-change page-id (uuid/random))])]
              (t/is (nil? (:error out))))))))))

(t/deftest migration-already-applied-by-another-reader-is-not-persisted
  ;; Two readers see the migration pending; the first to get the lock migrates
  ;; and persists. The second must re-check on its locked read and write
  ;; nothing (a second write would create another object for the same data).
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id]} (create-file!)
          fired?  (atom false)
          pointer (atom nil)]

      (force-migration! file-id)

      (with-redefs [fmg/need-migration?
                    (let [orig fmg/need-migration?]
                      (fn [file]
                        (let [result (orig file)]
                          (when (and result (compare-and-set! fired? false true))
                            ;; The other reader wins the lock, migrates and
                            ;; persists before this one gets it.
                            (db/tx-run! th/*system*
                                        (fn [cfg] (bfc/get-file cfg file-id)))
                            (reset! pointer (:storage-object-id (file-data-row file-id))))
                          result)))]

        (db/tx-run! th/*system*
                    (fn [cfg] (bfc/get-file cfg file-id)))

        (t/testing "the reader that lost the race does not write"
          (t/is (uuid? @pointer))
          (t/is (= @pointer (:storage-object-id (file-data-row file-id)))))

        (t/testing "the file ends migrated"
          (t/is (seq (th/db-query :file-migration
                                  {:file-id file-id
                                   :name migration-name}))))))))

(t/deftest migration-read-loads-the-file-data-once
  ;; The probe decides before resolving or decoding its payload, so the
  ;; migration path keeps a single decoded copy of the file in the heap.
  (let [{:keys [file-id]} (create-file!)
        reads (atom 0)]

    (force-migration! file-id)

    (with-redefs [fdata/resolve-file-data
                  (let [orig fdata/resolve-file-data]
                    (fn [cfg file]
                      (when (= file-id (:id file))
                        (swap! reads inc))
                      (orig cfg file)))]

      (db/tx-run! th/*system*
                  (fn [cfg] (bfc/get-file cfg file-id)))

      (t/is (= 1 @reads)))))

(t/deftest realize-runs-once-per-read-path
  ;; `fdata/realize` is a full walk of the decoded data. The read owns it once
  ;; per path; the migration path pays it twice on purpose, once inside
  ;; `migrate-file` (the chain needs plain data) and once on its result.
  (let [{:keys [file-id]} (create-file!)
        calls (atom 0)
        read! (fn [opts]
                (reset! calls 0)
                (with-redefs [fdata/realize
                              (let [orig fdata/realize]
                                (fn [cfg file]
                                  (swap! calls inc)
                                  (orig cfg file)))]
                  (db/tx-run! th/*system*
                              (fn [cfg] (bfc/get-file cfg file-id opts)))))]
    (t/testing "a plain read realizes once"
      (read! {:realize? true})
      (t/is (= 1 @calls)))

    (t/testing "a read-only read realizes once"
      (read! {:realize? true :read-only? true})
      (t/is (= 1 @calls)))

    (t/testing "the migration path realizes twice"
      (force-migration! file-id)
      (read! {:realize? true})
      (t/is (= 2 @calls)))))

(t/deftest row-only-read-resolves-the-applied-migrations-on-demand
  ;; A row-only read resolves the applied migrations by default, because the
  ;; row can be completed later and the caller may need them; the explicit
  ;; opt-out leaves them out.
  (let [{:keys [file-id]} (create-file!)
        with-migrations    (bfc/get-file th/*system* file-id :load-data? false)
        without            (bfc/get-file th/*system* file-id
                                         :load-data? false
                                         :load-migrations? false)]
    (t/is (seq (:migrations with-migrations)))
    (t/is (nil? (:migrations without)))))

(t/deftest migrating-read-returns-the-pointer-it-persisted
  ;; The map a migrating read returns must carry the pointer of the row it
  ;; left: a caller that writes with it touches that object instead of the
  ;; replaced one. The storage GC freezes a referenced object, so a write
  ;; that misses it leaks the blob forever.
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id]} (create-file!)]
      (force-migration! file-id)
      (let [file (db/tx-run! th/*system*
                             (fn [cfg] (bfc/get-file cfg file-id)))
            left (:storage-object-id (file-data-row file-id))]

        (t/testing "the read reports the pointer of the persisted row"
          (t/is (uuid? left))
          (t/is (= left (:storage-object-id file))))

        ;; Freeze the object while the row still references it, as the storage
        ;; GC does; the later write must touch it (see the concurrent-save
        ;; test for the same technique).
        (th/db-update! :storage-object {:touched-at nil} {:id left})

        (db/tx-run! th/*system*
                    (fn [cfg] (bfc/update-file! cfg file)))

        (let [row (file-data-row file-id)]
          (t/testing "the write replaces the row and touches the object it left"
            (t/is (not= left (:storage-object-id row)))
            (t/is (some? (:touched-at (storage-object left))))))))))

(t/deftest read-completes-with-a-single-row-read
  ;; The common read is one row read (with its data columns) and
  ;; `attach-file-data` completes it.
  (let [{:keys [file-id page-id]} (create-file!)
        [file sqls] (th/read-recording-sql
                     #(db/tx-run! th/*system*
                                  (fn [cfg] (bfc/get-file cfg file-id))))]
    (t/is (= [bfc/sql:get-file] sqls))
    (t/is (some? (get-in file [:data :pages-index page-id])))))

(t/deftest only-a-persisted-migration-reads-the-applied-ids-separately
  ;; The payload SELECT includes the IDs on both the initial and locked
  ;; reads. A separate query is needed only to return the set after writing.
  (let [{:keys [file-id]} (create-file!)
        calls (atom 0)
        read! (fn []
                (reset! calls 0)
                (with-redefs [fmigr/resolve-applied-migrations
                              (let [orig fmigr/resolve-applied-migrations]
                                (fn [cfg file]
                                  (swap! calls inc)
                                  (orig cfg file)))]
                  (db/tx-run! th/*system*
                              (fn [cfg] (bfc/get-file cfg file-id)))))]

    (read!)
    (t/is (zero? @calls))

    (force-migration! file-id)
    (read!)
    (t/is (= 1 @calls))))

(t/deftest payload-read-can-omit-migration-ids
  (let [{:keys [file-id]} (create-file!)
        [file sqls] (th/read-recording-sql
                     #(bfc/get-file th/*system* file-id
                                    :migrate? false :load-migrations? false))]
    (t/is (some? (:data file)))
    (t/is (not (contains? file :migrations)))
    (t/is (= [(str bfc/sql:files-with-data " WHERE f.id = ?")] sqls))))

(t/deftest payload-read-preserves-the-applied-migration-order
  (let [{:keys [file-id]} (create-file!)]
    (th/db-delete! :file-migration {:file-id file-id})
    (th/db-insert! :file-migration {:file-id file-id :name "z" :created-at (ct/in-past "2h")})
    (th/db-insert! :file-migration {:file-id file-id :name "a" :created-at (ct/in-past "1h")})
    (let [file (bfc/get-file th/*system* file-id :migrate? false)]
      (t/is (set? (:migrations file)))
      (t/is (= ["z" "a"] (vec (:migrations file)))))))

(t/deftest payload-read-with-no-applied-migrations-returns-nil-migrations
  (let [{:keys [file-id]} (create-file!)]
    (th/db-delete! :file-migration {:file-id file-id})
    (let [file (bfc/get-file th/*system* file-id :migrate? false)]
      (t/is (contains? file :migrations))
      (t/is (nil? (:migrations file))))))

(t/deftest migration-read-rereads-the-row-under-lock
  ;; The first read decides; only when a migration is pending the row is read
  ;; again, after taking the `file` row lock in a separate statement.
  (let [{:keys [file-id]} (create-file!)]
    (force-migration! file-id)
    (let [[_ sqls] (th/read-recording-sql
                    #(db/tx-run! th/*system*
                                 (fn [cfg] (bfc/get-file cfg file-id))))]
      (t/is (= [bfc/sql:get-file
                (str bfc/sql:get-minimal-file " FOR UPDATE of f")
                bfc/sql:get-file]
               sqls)))))

(defn- get-backend-pid
  [cfg]
  (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))

(t/deftest locked-read-gets-the-payload-committed-by-the-lock-holder
  ;; With READ COMMITTED, a SELECT that joins file_data and locks only file
  ;; can return the updated file row with the old payload from its snapshot.
  ;; Wait for PostgreSQL to confirm the reader is blocked before committing.
  (let [{:keys [file-id page-id]} (create-file!)
        reader-pid (promise)
        page-path  [:data :pages-index page-id :name]
        page-name  "Page from the committed writer"
        reader
        (db/tx-run!
         th/*system*
         (fn [cfg]
           (let [writer-pid (get-backend-pid cfg)
                 file       (bfc/get-file cfg file-id :lock-for-update? true :realize? true)]
             (bfc/update-file! cfg (assoc-in file page-path page-name) :revn 1)
             (let [reader (future
                            (db/tx-run! th/*system*
                                        (fn [cfg]
                                          (deliver reader-pid (get-backend-pid cfg))
                                          (bfc/get-file cfg file-id
                                                        :lock-for-update? true
                                                        :realize? true))))
                   pid    (deref reader-pid 10000 ::timeout)]
               (t/is (integer? pid))
               (when (integer? pid)
                 (let [deadline (+ (System/nanoTime) 10000000000)]
                   (t/is (loop []
                           (cond
                             (:blocked (db/exec-one! cfg
                                                     ["SELECT ?::integer = ANY(pg_blocking_pids(?::integer)) AS blocked"
                                                      writer-pid pid]))
                             true

                             (or (realized? reader) (> (System/nanoTime) deadline))
                             false

                             :else
                             (recur))))))
               reader))))
        file (deref reader 10000 ::timeout)]
    (t/is (= 1 (:revn file)))
    (t/is (= page-name (get-in file page-path)))))

(t/deftest locked-read-skips-the-payload-when-the-file-is-locked
  (let [{:keys [file-id]} (create-file!)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/get-file cfg file-id :lock-for-update? true)
                  (let [[file sqls] (th/read-recording-sql
                                     #(bfc/get-file th/*system* file-id
                                                    :lock-for-update? true
                                                    :skip-locked? true
                                                    :load-migrations? false))]
                    (t/is (nil? file))
                    (t/is (= [(str bfc/sql:get-minimal-file " FOR UPDATE of f SKIP LOCKED")]
                             sqls)))))))

(t/deftest already-locked-migration-does-not-reread-the-payload
  (let [{:keys [file-id]} (create-file!)]
    (force-migration! file-id)
    (let [[file sqls] (th/read-recording-sql
                       #(bfc/get-file th/*system* file-id :lock-for-update? true))]
      (t/is (contains? (:migrations file) migration-name))
      (t/is (= [(str bfc/sql:get-minimal-file " FOR UPDATE of f")
                bfc/sql:get-file]
               sqls)))))

(t/deftest an-unlocked-read-pairs-the-payload-with-its-applied-migrations
  (let [{:keys [file-id page-id] :as file} (create-file!)
        {:keys [shape-id]} (prepare-legacy-page file)
        path      [:data :pages-index page-id :objects shape-id :applied-tokens]
        get-row   db/get-with-sql
        fetched   (promise)
        committed (promise)
        old-id    (get-fragment-id file-id page-id)]
    (force-migration! file-id)
    (let [before (bfc/get-file th/*system* file-id :migrate? false :realize? true)]
      (t/is (= {:stroke-width "stroke.sizing"} (get-in before path)))
      (t/is (not (contains? (:migrations before) migration-name)))
      (with-redefs [db/get-with-sql
                    (fn [conn [sql id :as query] & opts]
                      (let [row (apply get-row conn query opts)]
                        (when (and (= sql bfc/sql:get-file)
                                   (= id file-id)
                                   (db/read-only? conn))
                          (deliver fetched true)
                          (when-not (deref committed 10000 nil)
                            (throw (ex-info "test did not commit the migration" {}))))
                        row))]
        (let [reader (future (bfc/get-file (assoc th/*system* ::db/read-only true)
                                           file-id :migrate? false :realize? true))
              writer (try
                       (t/is (true? (deref fetched 10000 nil)))
                       (bfc/get-file th/*system* file-id :realize? true)
                       (finally (deliver committed true)))
              result (deref reader 10000 ::timeout)]
          (t/is (= "stroke.sizing" (get-in writer (conj path :stroke-width-top))))
          (t/is (contains? (:migrations writer) migration-name))
          (t/is (not= old-id (get-fragment-id file-id page-id)))
          (t/is (= (:version before) (:version writer)))
          (t/is (= (:revn before) (:revn writer)))
          (t/is (= (get-in before path) (get-in result path)))
          (t/is (= (:migrations before) (:migrations result))))))))

(t/deftest locked-payload-read-requires-an-active-transaction
  (let [{:keys [file-id]} (create-file!)]
    (t/is (thrown-with-msg? IllegalArgumentException #"active transaction"
                            (bfc/get-file th/*system* file-id
                                          :read-only? true
                                          :lock-for-update? true)))))

(t/deftest read-only-migration-never-writes
  ;; A read-only context migrates in memory: no lock, no row write and no
  ;; storage write. The pending migration stays pending.
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id page-id]} (create-file!)
          pointer (:storage-object-id (file-data-row file-id))]

      (force-migration! file-id)

      (let [returned (db/tx-run! th/*system*
                                 (fn [cfg] (bfc/get-file cfg file-id :read-only? true)))]

        (t/testing "the read returns migrated, realized data"
          (t/is (not (pmap/pointer-map? (get-in returned [:data :pages-index page-id])))))

        (t/testing "nothing is persisted"
          (t/is (= pointer (:storage-object-id (file-data-row file-id))))
          (t/is (empty? (th/db-query :file-migration
                                     {:file-id file-id
                                      :name migration-name}))))))))

(t/deftest read-only-cfg-migration-never-writes
  ;; A cfg marked `::db/read-only` migrates in memory too: `db/tx-run!` opens
  ;; the transaction read-only, `get-file*` sees the connection read-only and
  ;; takes the no-persist branch. The config flag that fills this key is
  ;; legacy, but the key is set by hand (objects-gc, the REPL), so the read
  ;; must keep working under it.
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id page-id]} (create-file!)
          pointer (:storage-object-id (file-data-row file-id))]

      (force-migration! file-id)

      (let [returned (db/tx-run! (assoc th/*system* ::db/read-only true)
                                 (fn [cfg] (bfc/get-file cfg file-id)))]

        (t/testing "the read returns migrated data"
          (t/is (not (pmap/pointer-map? (get-in returned [:data :pages-index page-id])))))

        (t/testing "nothing is persisted"
          (t/is (= pointer (:storage-object-id (file-data-row file-id))))
          (t/is (empty? (th/db-query :file-migration
                                     {:file-id file-id
                                      :name migration-name}))))))))

(t/deftest read-only-read-does-not-open-a-transaction
  ;; A read-only read takes no lock and writes nothing, so `get-file` runs it
  ;; on a plain connection instead of opening a transaction of its own. The
  ;; redefinition proves both directions: the same call without the option
  ;; does open one.
  (let [{:keys [file-id]} (create-file!)]
    (with-redefs [db/tx-run! (fn [& _]
                               (throw (ex-info "opened a transaction" {})))]
      (t/is (some? (bfc/get-file th/*system* file-id :read-only? true)))
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (bfc/get-file th/*system* file-id))))))
