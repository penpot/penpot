;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.offload-file-data-test
  (:require
   [app.binfile.common :as bfc]
   [app.binfile.v3 :as v3]
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.jobs :as jobs]
   [app.jobs.metrics :as metrics]
   [app.main :as main]
   [app.metrics :as mtx]
   [app.metrics.definition :as-alias mdef]
   [app.rpc :as-alias rpc]
   [app.storage :as sto]
   [app.storage.gc-touched :as gc-touched]
   [app.storage.tmp :as tmp]
   [app.tasks.offload-file-data :as offload]
   [app.util.blob :as blob]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [datoteka.io :as io]
   [integrant.core :as ig])
  (:import
   io.prometheus.client.Counter
   io.prometheus.client.Counter$Child
   java.util.Arrays))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- db-rows
  [file-id]
  (th/db-query :file-data {:file-id file-id}))

(defn- create-file
  [i profile]
  (th/create-file* i {:profile-id (:id profile)
                      :project-id (:default-project-id profile)
                      :is-shared false}))

(t/deftest offloads-file-data-to-storage
  (let [profile (th/create-profile* 1)
        file    (create-file 1 profile)
        before  (db-rows (:id file))]

    (t/is (pos? (count before)))
    (t/is (every? #(= "db" (:backend %)) before))

    (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
      (t/is (= (count before) (:offloaded result)))
      (t/is (zero? (:skipped result))))

    (let [after (db-rows (:id file))]
      (t/is (= (count before) (count after)))
      (t/is (every? #(= "storage" (:backend %)) after))
      (t/is (every? #(nil? (:data %)) after)))))

(t/deftest offloads-a-file-data-row-with-metadata
  (let [profile  (th/create-profile* 1)
        file     (create-file 1 profile)
        params   {:file-id (:id file) :id (:id file)}
        metadata (db/json {"generated-by" "offload-test"
                           "storage-ref-id" "legacy-metadata"})]

    (th/db-update! :file-data {:metadata metadata} params)

    (let [before (th/db-get :file-data params)
          result (th/run-task! :offload-file-data {:file-id (:id file)})
          row    (th/db-get :file-data params)]
      (t/is (pos? (:offloaded result)))
      (t/is (= "storage" (:backend row)))
      (t/is (uuid? (:storage-object-id row)))
      (t/is (some? (:metadata before)))
      (t/is (= (:metadata before) (:metadata row))))))

(t/deftest offloads-a-file-data-row-with-a-json-null-metadata
  (let [profile (th/create-profile* 1)
        file    (create-file 1 profile)
        params  {:file-id (:id file) :id (:id file)}]

    (th/db-exec! ["UPDATE file_data SET metadata = 'null'::jsonb
                    WHERE file_id = ? AND id = ?"
                  (:id file) (:id file)])

    (let [before (th/db-get :file-data params)
          result (th/run-task! :offload-file-data {:file-id (:id file)})
          row    (th/db-get :file-data params)]
      (t/is (pos? (:offloaded result)))
      (t/is (= "storage" (:backend row)))
      (t/is (uuid? (:storage-object-id row)))
      (t/is (some? (:metadata before)))
      (t/is (= (:metadata before) (:metadata row))))))

(t/deftest skips-file-locked-by-another-transaction
  (let [profile (th/create-profile* 1)
        file    (create-file 1 profile)
        before  (db-rows (:id file))
        locked  (promise)
        release (promise)
        holder  (future
                  (db/tx-run! th/*system*
                              (fn [{:keys [::db/conn]}]
                                (db/exec-one! conn ["SELECT id FROM file WHERE id = ? FOR UPDATE" (:id file)])
                                (deliver locked true)
                                @release
                                :held)))]

    (t/is (= true (deref locked 10000 ::timeout)))

    (try
      (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
        (t/is (= 0 (:offloaded result)))
        (t/is (= 1 (:skipped result))))
      (finally
        (deliver release true)
        (deref holder 10000 ::timeout)))

    (let [after (db-rows (:id file))]
      (t/is (= (count before) (count after)))
      (t/is (every? #(= "db" (:backend %)) after)))))

(t/deftest skips-missing-and-deleted-files
  (let [result (th/run-task! :offload-file-data {:file-id (uuid/next)})]
    (t/is (= 0 (:offloaded result)))
    (t/is (= 1 (:skipped result))))

  (let [profile (th/create-profile* 1)
        file    (create-file 1 profile)
        _       (th/db-update! :file {:deleted-at (ct/now)} {:id (:id file)})
        before  (db-rows (:id file))
        result  (th/run-task! :offload-file-data {:file-id (:id file)})]
    (t/is (= 0 (:offloaded result)))
    (t/is (= 1 (:skipped result)))
    (let [after (db-rows (:id file))]
      (t/is (= (count before) (count after)))
      (t/is (every? #(= "db" (:backend %)) after)))))

(defn- row-bytes
  [{:keys [data]}]
  (if (bytes? data)
    (alength ^bytes data)
    0))

(t/deftest summary-reports-rows-and-bytes
  (let [profile        (th/create-profile* 1)
        file           (create-file 1 profile)
        before         (db-rows (:id file))
        expected-bytes (reduce + 0 (map row-bytes before))]

    (t/is (pos? (count before)))
    (t/is (every? some? (map :data before)))
    (t/is (pos? expected-bytes))

    (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
      (t/is (= (count before) (:offloaded result)))
      (t/is (= expected-bytes (:bytes result)))
      (t/is (zero? (:skipped result))))

    ;; A second run is a no-op: nothing left on the hot storage.
    (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
      (t/is (= 0 (:offloaded result)))
      (t/is (= 0 (:bytes result)))
      (t/is (zero? (:skipped result))))))

(t/deftest storage-failure-aborts-only-that-file
  (let [profile  (th/create-profile* 1)
        file-a   (create-file 1 profile)
        file-b   (create-file 2 profile)
        real-put @#'sto/put-object!
        failing  (fn [storage params]
                   (if (= (:file-id params) (:id file-a))
                     (throw (ex-info "storage is down" {:file-id (:id file-a)}))
                     (real-put storage params)))]

    ;; The failing file aborts as a whole: every row stays on hot storage.
    (with-redefs [sto/put-object! failing]
      (t/is (thrown? Exception
                     (th/run-task! :offload-file-data {:file-id (:id file-a)}))))

    (let [rows-a (db-rows (:id file-a))]
      (t/is (pos? (count rows-a)))
      (t/is (every? #(= "db" (:backend %)) rows-a))
      (t/is (every? some? (map :data rows-a))))

    ;; The other file is independent and offloads while storage is down for A.
    (with-redefs [sto/put-object! failing]
      (let [result (th/run-task! :offload-file-data {:file-id (:id file-b)})]
        (t/is (pos? (:offloaded result)))
        (t/is (pos? (:bytes result)))
        (t/is (zero? (:skipped result)))))

    (t/is (every? #(= "storage" (:backend %)) (db-rows (:id file-b))))

    ;; Once storage recovers, a retry converges with no leftovers on hot.
    (let [result (th/run-task! :offload-file-data {:file-id (:id file-a)})]
      (t/is (pos? (:offloaded result)))
      (t/is (pos? (:bytes result)))
      (t/is (zero? (:skipped result))))

    (let [rows-a (db-rows (:id file-a))]
      (t/is (every? #(= "storage" (:backend %)) rows-a))
      (t/is (every? #(nil? (:data %)) rows-a)))))

(defn- make-metrics
  []
  (ig/init-key :app.metrics/metrics
               {:default (select-keys main/default-metrics
                                      [:file-data-offload-rows
                                       :file-data-offload-bytes
                                       :file-data-offload-timing])}))

(defn- offload-cfg
  [metrics]
  (-> th/*system*
      (assoc ::mtx/metrics metrics)
      (assoc ::sto/storage (assoc (::sto/storage th/*system*)
                                  ::mtx/metrics metrics))))

(defn- counter-value
  [metrics id labels]
  (let [collector (mtx/get-collector metrics id)
        instance  (::mdef/instance collector)
        child     (.labels ^Counter instance (into-array String labels))]
    (.get ^Counter$Child child)))

(def ^:private known-types
  ["main" "snapshot" "fragment"])

(defn- total-counter
  [metrics id]
  (reduce + 0 (map #(counter-value metrics id [%]) known-types)))

(defn- create-snapshot-row
  [profile file-id]
  (let [out (th/command! {::th/type :create-file-snapshot
                          ::rpc/profile-id (:id profile)
                          :file-id file-id
                          :label "before-offload"})]
    (t/is (nil? (:error out)))
    (th/db-get :file-data {:file-id file-id :id (get-in out [:result :id])})))

(defn- get-data-row
  [file-id id]
  (th/db-get :file-data {:file-id file-id :id id}
             {::db/remove-deleted false}))

(defn- mark-snapshot
  [{:keys [file-id id]} deleted-at]
  (th/run-task! :delete-object {:object :snapshot
                                :file-id file-id
                                :id id
                                :deleted-at deleted-at}))

(t/deftest skips-already-marked-snapshot-before-upload
  (let [profile     (th/create-profile* 1 {:is-active true})
        file-id     (:id (create-file 1 profile))
        snapshot    (create-snapshot-row profile file-id)
        snapshot-id (:id snapshot)
        uploaded    (volatile! #{})
        put-object  sto/put-object!]
    (mark-snapshot snapshot (ct/in-future {:days 1}))
    (with-redefs [sto/put-object! (fn [storage params]
                                    (vswap! uploaded conj (:id params))
                                    (put-object storage params))]
      (t/is (pos? (:offloaded (th/run-task! :offload-file-data {:file-id file-id})))))
    (t/is (contains? @uploaded file-id))
    (t/is (not (contains? @uploaded snapshot-id)))
    (let [after (get-data-row file-id snapshot-id)]
      (t/is (some? (:deleted-at after)))
      (t/is (= "db" (:backend after)))
      (t/is (= (vec (:data snapshot)) (vec (:data after)))))))

(defn- offload-while-snapshot-changes
  [cfg {:keys [file-id id]} change]
  (let [put-object sto/put-object!
        uploaded   (promise)
        resume     (promise)]
    (with-redefs [sto/put-object! (fn [storage params]
                                    (let [object (put-object storage params)]
                                      (when (= id (:id params))
                                        (deliver uploaded (:id object))
                                        (when (= ::timeout (deref resume 30000 ::timeout))
                                          (throw (ex-info "offload barrier timed out" {}))))
                                      object))]
      (let [offloading (future (offload/execute-offload-file-data cfg {:file-id file-id}))]
        (try
          (let [storage-id (deref uploaded 10000 ::timeout)]
            (t/is (uuid? storage-id))
            (when (uuid? storage-id)
              (change))
            (deliver resume true)
            [storage-id (deref offloading 10000 ::timeout)])
          (finally
            (deliver resume true)
            (deref offloading 10000 ::timeout)))))))

(t/deftest offload-does-not-undo-a-concurrent-snapshot-deletion
  (let [metrics     (make-metrics)
        profile     (th/create-profile* 1 {:is-active true})
        file-id     (:id (create-file 1 profile))
        snapshot    (create-snapshot-row profile file-id)
        snapshot-id (:id snapshot)
        deleted-at  (ct/truncate (ct/now) :millisecond)
        live-rows   (remove #(= snapshot-id (:id %)) (db-rows file-id))
        storage     (sto/resolve th/*system*)
        [storage-id summary]
        (offload-while-snapshot-changes
         (offload-cfg metrics)
         snapshot
         (fn []
           (mark-snapshot snapshot deleted-at)
           (t/is (= deleted-at (:deleted-at (get-data-row file-id snapshot-id))))
           (th/run-task! :objects-gc {:skip-delay true})
           (t/testing "GC can purge snapshot history but skips its payload while offload holds the file lock"
             (t/is (nil? (th/db-get :file-change {:file-id file-id :id snapshot-id}
                                    {::db/remove-deleted false})))
             (t/is (= deleted-at (:deleted-at (get-data-row file-id snapshot-id)))))))]
    (let [after (get-data-row file-id snapshot-id)]
      (t/is (= deleted-at (:deleted-at after)))
      (t/is (= "db" (:backend after)))
      (t/is (= (vec (:data snapshot)) (vec (:data after))))
      (t/is (nil? (:storage-object-id after))))
    (t/is (= (count live-rows) (:offloaded summary)))
    (t/is (zero? (:skipped summary)))
    (t/is (= (reduce + 0 (map row-bytes live-rows)) (:bytes summary)))
    (t/is (zero? (counter-value metrics :file-data-offload-rows ["snapshot"])))
    (t/is (zero? (counter-value metrics :file-data-offload-bytes ["snapshot"])))
    (t/is (some? (:touched-at (th/db-get :storage-object {:id storage-id}))))
    ;; With the file lock released, both collectors can finish their work.
    (th/run-task! :storage-gc-touched {:skip-delay true})
    (t/is (nil? (sto/get-object storage storage-id)))
    (th/run-task! :objects-gc {:skip-delay true})
    (t/is (nil? (get-data-row file-id snapshot-id)))))

(t/deftest offload-does-not-move-a-different-row-version
  (let [profile     (th/create-profile* 1 {:is-active true})
        file-id     (:id (create-file 1 profile))
        snapshot    (create-snapshot-row profile file-id)
        snapshot-id (:id snapshot)
        metadata    (db/json {"generated-by" "new-version"})]
    (offload-while-snapshot-changes
     th/*system*
     snapshot
     #(th/db-update! :file-data {:metadata metadata} {:file-id file-id :id snapshot-id}))
    (let [after (get-data-row file-id snapshot-id)]
      (t/is (nil? (:deleted-at after)))
      (t/is (= "db" (:backend after)))
      (t/is (= {:generated-by "new-version"}
               (db/decode-json-pgobject (:metadata after))))
      (t/is (= (vec (:data snapshot)) (vec (:data after)))))))

(t/deftest offload-preserves-the-shared-fragment-id-and-bytes
  (let [profile     (th/create-profile* 1 {:is-active true})
        file-id     (:id (create-file 1 profile))
        main        (get-data-row file-id file-id)
        snapshot    (create-snapshot-row profile file-id)
        root-data   (blob/decode (:data main))
        page-id     (first (:pages root-data))
        fragment-id (pmap/get-id (get-in root-data [:pages-index page-id]))
        fragment    (get-data-row file-id fragment-id)]
    (t/is (= fragment-id
             (-> (blob/decode (:data snapshot))
                 (get-in [:pages-index page-id])
                 (pmap/get-id))))
    (t/is (= "fragment" (:type fragment)))
    (t/is (= {:file-id file-id :kind :page :page-id page-id}
             (-> (get-in root-data [:pages-index page-id])
                 meta (select-keys [:file-id :kind :page-id]))))
    (t/is (= {:kind "page" :page-id (str page-id)}
             (db/decode-json-pgobject (:metadata fragment))))
    (t/is (= {:kind :page :page-id page-id}
             (fdata/decode-fragment-metadata (:metadata fragment))))

    (th/run-task! :offload-file-data {:file-id file-id})

    (db/tx-run! th/*system*
                (fn [cfg]
                  (doseq [{:keys [id data] :as before} [main snapshot fragment]]
                    (let [after    (db/get* cfg :file-data {:file-id file-id :id id})
                          resolved (fdata/resolve-file-data cfg after)]
                      (t/is (= "storage" (:backend after)))
                      (t/is (= (dissoc before :backend :data)
                               (dissoc after :backend :storage-object-id)))
                      (t/is (= (vec data) (vec (:data resolved))))))))))

(t/deftest metric-definitions-are-pinned
  (let [defs main/default-metrics]
    (t/is (= "penpot_file_data_offload_rows_total"
             (get-in defs [:file-data-offload-rows ::mdef/name])))
    (t/is (= ["type"]
             (get-in defs [:file-data-offload-rows ::mdef/labels])))
    (t/is (= :counter
             (get-in defs [:file-data-offload-rows ::mdef/type])))
    (t/is (= "penpot_file_data_offload_bytes_total"
             (get-in defs [:file-data-offload-bytes ::mdef/name])))
    (t/is (= ["type"]
             (get-in defs [:file-data-offload-bytes ::mdef/labels])))
    (t/is (= :counter
             (get-in defs [:file-data-offload-bytes ::mdef/type])))
    (t/is (= "penpot_file_data_offload_timing_ms"
             (get-in defs [:file-data-offload-timing ::mdef/name])))
    (t/is (= ["result"]
             (get-in defs [:file-data-offload-timing ::mdef/labels])))
    (t/is (= :histogram
             (get-in defs [:file-data-offload-timing ::mdef/type])))
    (t/is (= [1 10 50 100 500 1000 5000 10000 30000 60000 300000]
             (get-in defs [:file-data-offload-timing ::mdef/buckets])))))

(t/deftest success-emits-rows-and-bytes
  (let [metrics (make-metrics)
        profile (th/create-profile* 1)
        file    (create-file 1 profile)
        result  (offload/execute-offload-file-data (offload-cfg metrics)
                                                   {:file-id (:id file)})]
    (t/is (pos? (:offloaded result)))
    (t/is (= (double (:offloaded result))
             (total-counter metrics :file-data-offload-rows)))
    (t/is (= (double (:bytes result))
             (total-counter metrics :file-data-offload-bytes)))
    (t/is (pos? (counter-value metrics :file-data-offload-rows ["main"])))
    (t/is (pos? (total-counter metrics :file-data-offload-rows)))))

(t/deftest rollback-does-not-count-moved-rows
  (let [metrics (make-metrics)
        profile (th/create-profile* 1)
        file-id (:id (create-file 1 profile))]
    (offload/execute-offload-file-data (offload-cfg metrics)
                                       {:file-id file-id :rollback? true})
    (t/is (every? #(= "db" (:backend %)) (db-rows file-id)))
    (t/is (zero? (total-counter metrics :file-data-offload-rows)))
    (t/is (zero? (total-counter metrics :file-data-offload-bytes)))))

(t/deftest skip-records-skip-and-nothing-else
  (let [durations (volatile! [])
        rows      (volatile! [])
        bytes     (volatile! [])]
    (with-redefs [metrics/record-offload-duration (fn [_ result _] (vswap! durations conj result) nil)
                  metrics/record-offload-rows (fn [_ type amount] (vswap! rows conj [type amount]) nil)
                  metrics/record-offload-bytes (fn [_ type amount] (vswap! bytes conj [type amount]) nil)]
      (let [result (offload/execute-offload-file-data th/*system* {:file-id (uuid/next)})]
        (t/is (= 0 (:offloaded result)))
        (t/is (= 1 (:skipped result)))))
    (t/is (= [:skip] @durations))
    (t/is (empty? @rows))
    (t/is (empty? @bytes))))

(t/deftest error-records-error-and-rethrows
  (let [profile  (th/create-profile* 1)
        file     (create-file 1 profile)
        durations (volatile! [])
        real-put @#'sto/put-object!]
    (with-redefs [sto/put-object! (fn [_ _] (throw (ex-info "storage is down" {})))
                  metrics/record-offload-duration (fn [_ result _] (vswap! durations conj result) nil)]
      (t/is (thrown? Exception
                     (offload/execute-offload-file-data th/*system* {:file-id (:id file)}))))
    (t/is (= [:error] @durations))
    ;; Nothing was migrated: the whole file aborted.
    (t/is (every? #(= "db" (:backend %)) (db-rows (:id file))))))

(t/deftest missing-metrics-raises
  (let [params {::db/pool th/*pool*
                ::sto/storage (::sto/storage th/*system*)}]
    (t/is (thrown? AssertionError
                   (ig/assert-key :app.tasks.offload-file-data/job-def params)))
    (t/is (nil? (ig/assert-key :app.tasks.offload-file-data/job-def
                               (assoc params ::mtx/metrics (:app.metrics/metrics th/*system*)))))))

(t/deftest submit-validates-params-upfront
  (let [cfg th/*system*]
    (t/testing "valid params submit a durable job"
      (t/is (uuid? (jobs/submit cfg {::jobs/name   :offload-file-data
                                     ::jobs/params {:file-id (uuid/next)}}))))
    (t/testing "invalid params fail at submit instead of burning retries"
      (t/is (thrown? Exception
                     (jobs/submit cfg {::jobs/name   :offload-file-data
                                       ::jobs/params {}})))
      (t/is (thrown? Exception
                     (jobs/submit cfg {::jobs/name   :offload-file-data
                                       ::jobs/params {:file-id "not-a-uuid"}}))))))

(t/deftest file-gc-without-flag-does-not-enqueue-offload
  (t/is (not (contains? cf/flags :tiered-file-data-storage)))
  (let [profile (th/create-profile* 1)
        file    (create-file 1 profile)]
    (t/is (true? (th/run-legacy-file-gc {:file-id (:id file)})))
    (th/run-pending-jobs)
    (t/testing "no offload job was enqueued"
      (t/is (empty? (th/db-query :job {:name "offload-file-data"}))))
    (t/testing "every row stays on hot storage"
      (let [rows (db-rows (:id file))]
        (t/is (pos? (count rows)))
        (t/is (every? #(= "db" (:backend %)) rows))
        (t/is (every? some? (map :data rows)))))))

(defn- update-file!
  [& {:keys [profile-id file-id changes revn] :or {revn 0}}]
  (let [params {::th/type :update-file
                ::rpc/profile-id profile-id
                :id file-id
                :session-id (uuid/random)
                :revn revn
                :vern 0
                :features cfeat/supported-features
                :changes changes}
        out    (th/command! params)]
    (t/is (nil? (:error out)))
    (:result out)))

(defn- add-page-with-rect
  [profile file page-id shape-id]
  (update-file!
   :file-id (:id file)
   :profile-id (:id profile)
   :changes
   [{:type :add-page
     :name "test"
     :id page-id}
    {:type :add-obj
     :page-id page-id
     :id shape-id
     :parent-id uuid/zero
     :frame-id uuid/zero
     :components-v2 true
     :obj (cts/setup-shape
           {:id shape-id
            :name "rect"
            :frame-id uuid/zero
            :parent-id uuid/zero
            :type :rect})}]))

(defn- get-file-data
  [profile file-id]
  (let [out (th/command! {::th/type :get-file
                          ::rpc/profile-id (:id profile)
                          :id file-id})]
    (t/is (nil? (:error out)))
    (get-in out [:result :data])))

(defn- get-pointer-realized-data
  "The file data a client that declares no feature receives: pointers
  materialized and `ObjectsMap` kept as is (objects-map is not negotiated).

  Runs inside a transaction: resolving a cold-storage fragment reuses the
  connection."
  [file-id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (let [file (fdata/realize-pointers cfg (bfc/get-file cfg file-id))]
                  (:data file)))))

(defn- with-upload-boundary
  [row-id on-upload run]
  (let [put-object sto/put-object!]
    (with-redefs [sto/put-object! (fn [storage params]
                                    (let [object (put-object storage params)]
                                      (when (= row-id (:id params))
                                        (on-upload (:id object)))
                                      object))]
      (run))))

(defn- mark-unattached-upload
  [object-id]
  ;; The upload committed on the storage pool; the file transaction
  ;; still has no reference. Run GC on a separate connection.
  (let [storage (sto/resolve th/*system*)]
    (t/is (some? (sto/get-object storage object-id)))
    (t/is (pos? (:delete (th/run-task! :storage-gc-touched {:skip-delay true}))))
    (t/is (nil? (sto/get-object storage object-id)))))

(defn- assert-write-rejects-marked-upload
  [row-id write-row]
  (with-upload-boundary
    row-id
    mark-unattached-upload
    (fn []
      (let [cause (try
                    (write-row)
                    nil
                    (catch clojure.lang.ExceptionInfo cause cause))]
        (t/is (th/ex-of-code? cause :file-data-upload-unavailable))))))

(defn- assert-offload-keeps-hot-data-if-gc-wins
  [file-id row-id]
  (let [before (get-pointer-realized-data file-id)
        row    (get-data-row file-id row-id)]
    (with-upload-boundary
      row-id
      mark-unattached-upload
      #(th/run-task! :offload-file-data {:file-id file-id}))
    (let [after (get-data-row file-id row-id)]
      (t/is (= "db" (:backend after)))
      (t/is (nil? (:storage-object-id after)))
      (t/is (= (vec (:data row)) (vec (:data after)))))
    (t/is (= before (get-pointer-realized-data file-id)))))

(t/deftest offload-keeps-main-in-db-if-gc-marks-its-upload-first
  (let [profile (th/create-profile* 1)
        file-id (:id (create-file 1 profile))]
    (assert-offload-keeps-hot-data-if-gc-wins file-id file-id)))

(t/deftest offload-keeps-fragment-in-db-if-gc-marks-its-upload-first
  (let [profile (th/create-profile* 1)
        file-id (:id (create-file 1 profile))
        root    (blob/decode (:data (get-data-row file-id file-id)))
        pointer (get-in root [:pages-index (first (:pages root))])]
    (assert-offload-keeps-hot-data-if-gc-wins file-id (pmap/get-id pointer))))

(t/deftest root-upsert-rejects-a-marked-upload
  (let [profile (th/create-profile* 1)
        file-id (:id (create-file 1 profile))
        row     (get-data-row file-id file-id)]
    (assert-write-rejects-marked-upload
     file-id
     #(fdata/upsert! th/*system* (-> row
                                     (update :metadata fdata/decode-metadata)
                                     (assoc :backend "storage" :storage-object-id nil))))
    (let [after (get-data-row file-id file-id)]
      (t/is (= "db" (:backend after)))
      (t/is (= (vec (:data row)) (vec (:data after)))))))

(t/deftest fragment-insert-rejects-a-marked-upload
  (let [profile (th/create-profile* 1)
        file-id (:id (create-file 1 profile))
        before  (get-pointer-realized-data file-id)
        pointer (binding [pmap/*metadata* {:file-id file-id}]
                  (pmap/wrap {}))
        row-id  (pmap/get-id pointer)]
    (with-redefs [cf/config (assoc cf/config :file-data-backend "storage")]
      (assert-write-rejects-marked-upload
       row-id
       #(db/tx-run! th/*system*
                    (fn [cfg]
                      (let [file (bfc/get-file cfg file-id :lock-for-update? true)]
                        (bfc/update-file! cfg (assoc-in file [:data :components] pointer)))))))
    (t/is (nil? (get-data-row file-id row-id)))
    (t/is (= before (get-pointer-realized-data file-id)))))

(t/deftest gc-leaves-an-in-flight-offload-attach-alone
  (let [profile   (th/create-profile* 1)
        file-id   (:id (create-file 1 profile))
        before    (get-pointer-realized-data file-id)
        timestamp (ct/in-future {:minutes 1})
        scanned   (volatile! nil)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (with-upload-boundary
                    file-id
                    (fn [object-id]
                      (let [chunk (:chunk (gc-touched/get-chunk th/*pool* timestamp))]
                        (vreset! scanned (filterv #(= object-id (:id %)) chunk))))
                    #(offload/execute-offload-file-data cfg {:file-id file-id}))
                  (t/is (= 1 (count @scanned)))
                  ;; The candidate came from a real scan, before attachment.
                  ;; Its reference is still uncommitted on the other connection.
                  (db/tx-run! (assoc th/*system* ::gc-touched/timestamp timestamp)
                              (fn [{:keys [::db/conn] :as gc-cfg}]
                                (db/exec-one! conn ["SET LOCAL lock_timeout TO '2s'"])
                                (t/is (= [0 0] (gc-touched/process-chunk gc-cfg @scanned)))))))
    (let [object-id (:id (first @scanned))]
      (t/is (= object-id (:storage-object-id (get-data-row file-id file-id))))
      (t/is (some? (sto/get-object (sto/resolve th/*system*) object-id))))
    (t/is (= [1 0]
             (db/tx-run! (assoc th/*system* ::gc-touched/timestamp timestamp)
                         gc-touched/process-chunk @scanned)))
    (t/is (= before (get-pointer-realized-data file-id)))))

(t/deftest offload-uploads-all-rows-before-locking-storage
  (let [profile   (th/create-profile* 1)
        file-id   (:id (create-file 1 profile))
        row-count (count (db-rows file-id))
        uploaded  (volatile! #{})
        put-object sto/put-object!]
    (t/is (> row-count 1))
    (with-redefs [sto/put-object! (fn [storage params]
                                    (let [object (put-object storage params)
                                          ids    (vswap! uploaded conj (:id object))]
                                      (when (= row-count (count ids))
                                        ;; The scan uses FOR UPDATE SKIP LOCKED.
                                        ;; It must see all uploads, even the first.
                                        (let [chunk (:chunk (gc-touched/get-chunk th/*pool* (ct/now)))]
                                          (t/is (= ids (into #{} (map :id) chunk)))))
                                      object))]
      (t/is (= row-count (:offloaded (th/run-task! :offload-file-data {:file-id file-id})))))
    (t/is (= row-count (count @uploaded)))))

(t/deftest offloaded-file-reads-identically
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (create-file 1 profile)
        page-id  (uuid/next)
        shape-id (uuid/next)]
    (add-page-with-rect profile file page-id shape-id)

    (let [before-bfc (get-pointer-realized-data (:id file))
          before-rpc (get-file-data profile (:id file))]

      (t/is (some? (get-in before-bfc [:pages-index page-id :objects shape-id])))
      (t/is (= before-bfc before-rpc))

      (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
        (t/is (pos? (:offloaded result)))
        (t/is (every? #(= "storage" (:backend %)) (remove :deleted-at (db-rows (:id file))))))

      (t/testing "direct read resolves cold storage transparently"
        (t/is (= before-bfc (get-pointer-realized-data (:id file)))))

      (t/testing "rpc read resolves cold storage transparently"
        (t/is (= before-rpc (get-file-data profile (:id file))))))))

(t/deftest canonical-revision-survives-offload
  (let [profile   (th/create-profile* 1 {:is-active true})
        file-id   (:id (create-file 1 profile))
        page-id   (uuid/next)
        shape-id  (uuid/next)
        commit-id (uuid/next)
        group     (uuid/next)
        redo      [{:type :mod-obj
                    :id shape-id
                    :page-id page-id
                    :operations [{:type :set :attr :name :val "renamed before offload"}]}]
        commit    {:commit-id commit-id
                   :base-revn 1
                   :undo-group group
                   :tags []
                   :changes redo}]
    (add-page-with-rect profile {:id file-id} page-id shape-id)

    (let [{:keys [error result]}
          (with-redefs [cf/flags (conj cf/flags :file-catch-up)]
            (th/command! {::th/type :update-file-v2
                          ::rpc/profile-id (:id profile)
                          :id file-id
                          :session-id (uuid/next)
                          :features cfeat/supported-features
                          :revn 1
                          :vern 0
                          :commits [commit]}))]
      (t/is (nil? error))
      (t/is (= 2 (:saved-revn result)))
      (let [key     {:file-id file-id :id (get-in result [:written 0 :id])}
            before  (th/db-get :file-data key)
            changes (:changes (th/db-get :file-change key))]
        (t/is (= "db" (:backend before)))
        (t/is (= "revision" (:type before)))
        (t/is (nil? (:deleted-at before)))
        (t/is (some? (:catch-up-redo-sha256 (fdata/decode-metadata (:metadata before)))))
        (t/is (= {:commits [{:id commit-id
                             :base-revn 1
                             :undo-group group
                             :tags []
                             :redo-changes redo}]}
                 (blob/decode (:data before))))

        (th/run-task! :offload-file-data {:file-id file-id})

        (let [after (th/db-get :file-data key)
              cold  (:data (db/tx-run! th/*system* fdata/resolve-file-data after))
              cols  [:id :file-id :type :created-at :deleted-at :metadata]]
          (t/is (= "storage" (:backend after)))
          (t/is (nil? (:data after)))
          (t/is (uuid? (:storage-object-id after)))
          (t/is (= (select-keys before cols) (select-keys after cols)))
          (t/is (Arrays/equals ^bytes (:data before) ^bytes cold))
          (t/is (Arrays/equals ^bytes changes ^bytes (:changes (th/db-get :file-change key))))
          (t/is (= "renamed before offload"
                   (get-in (get-file-data profile file-id) [:pages-index page-id :objects shape-id :name]))))))))

(t/deftest snapshot-survives-offload
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (create-file 1 profile)
        page-id  (uuid/next)
        shape-id (uuid/next)]
    (add-page-with-rect profile file page-id shape-id)

    (let [out (th/command! {::th/type :create-file-snapshot
                            ::rpc/profile-id (:id profile)
                            :file-id (:id file)
                            :label "before-offload"})]
      (t/is (nil? (:error out)))
      (t/is (uuid? (get-in out [:result :id]))))

    (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
      (t/is (pos? (:offloaded result))))

    (th/run-task! :storage-gc-touched {:skip-delay true})

    ;; The main row points at a cold object, and the storage GC froze it
    ;; because the row still references it. The restore must touch it before
    ;; replacing the row, or the blob is never reclaimed.
    (let [sobject (:storage-object-id (th/db-get :file-data {:file-id (:id file)
                                                             :id (:id file)}))]
      (t/is (uuid? sobject))
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id sobject}
                                          {::db/remove-deleted false}))))

      (t/testing "live snapshot rows moved to cold storage"
        (let [snapshots (th/db-query :file-data {:file-id (:id file)
                                                 :type "snapshot"
                                                 :deleted-at nil})]
          (t/is (pos? (count snapshots)))
          (t/is (every? #(= "storage" (:backend %)) snapshots))
          (t/is (every? #(nil? (:data %)) snapshots))))

      (t/testing "snapshots are still listed"
        (let [out (th/command! {::th/type :get-file-snapshots
                                ::rpc/profile-id (:id profile)
                                :file-id (:id file)})]
          (t/is (nil? (:error out)))
          (t/is (some #(= "before-offload" (:label %)) (:result out)))))

      (let [snap-id (->> (:result (th/command! {::th/type :get-file-snapshots
                                                ::rpc/profile-id (:id profile)
                                                :file-id (:id file)}))
                         (filter #(= "before-offload" (:label %)))
                         first
                         :id)]
        (t/is (some? snap-id))

        (t/testing "snapshot preview does not expose the storage pointer"
          (let [out (th/command! {::th/type :get-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id (:id file)
                                  :id snap-id})]
            (t/is (nil? (:error out)))
            (t/is (not (contains? (:result out) :storage-object-id)))))

        (t/testing "snapshot restores from cold storage"
          (let [out (th/command! {::th/type :restore-file-snapshot
                                  ::rpc/profile-id (:id profile)
                                  :file-id (:id file)
                                  :id snap-id})]
            (t/is (nil? (:error out)))
            (t/is (some? (get-in (get-file-data profile (:id file))
                                 [:pages-index page-id :objects shape-id]))))))

      (t/testing "the replaced main object is touched for the storage GC"
        (t/is (some? (:touched-at (th/db-get :storage-object {:id sobject}
                                             {::db/remove-deleted false})))))

      (t/testing "the main row is back on hot storage without the old pointer"
        (let [row (th/db-get :file-data {:file-id (:id file) :id (:id file)})]
          (t/is (= "db" (:backend row)))
          (t/is (nil? (:storage-object-id row))))))))

(t/deftest write-after-offload-returns-to-hot-storage
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (create-file 1 profile)
        page-id  (uuid/next)
        shape-id (uuid/next)]

    (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
      (t/is (pos? (:offloaded result))))

    (let [main (th/db-get :file-data {:file-id (:id file) :type "main"})]
      (t/is (= "storage" (:backend main)))
      (t/is (nil? (:data main))))

    (add-page-with-rect profile file page-id shape-id)

    (t/testing "the new main row is back on hot storage"
      (let [main (th/db-get :file-data {:file-id (:id file) :type "main"})]
        (t/is (= "db" (:backend main)))
        (t/is (bytes? (:data main)))))

    (t/testing "the written content reads back"
      (t/is (some? (get-in (get-file-data profile (:id file))
                           [:pages-index page-id :objects shape-id]))))))

(t/deftest export-import-roundtrip-after-offload
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (create-file 1 profile)
        page-id  (uuid/next)
        shape-id (uuid/next)]
    (add-page-with-rect profile file page-id shape-id)

    (let [before (:data (bfc/get-file th/*system* (:id file) {:realize? true}))
          _      (th/run-task! :offload-file-data {:file-id (:id file)})
          output (tmp/tempfile :suffix ".zip")]

      (v3/export-files!
       (-> th/*system*
           (assoc ::bfc/file-ids #{(:id file)})
           (assoc ::bfc/export-type :detach-libraries)
           (assoc ::bfc/output (io/output-stream output))))

      (let [result   (-> th/*system*
                         (assoc ::bfc/project-id (:default-project-id profile))
                         (assoc ::bfc/profile-id (:id profile))
                         (assoc ::bfc/team-id (:default-team-id profile))
                         (assoc ::bfc/input output)
                         (v3/import-files!))
            imported (:data (bfc/get-file th/*system* (first (:file-ids result))
                                          {:realize? true}))]
        (t/is (= 1 (count (:file-ids result))))
        (t/is (= (set (keys (:pages-index before)))
                 (set (keys (:pages-index imported)))))
        (t/is (= (get-in before [:pages-index page-id :name])
                 (get-in imported [:pages-index page-id :name])))
        (t/is (some? (get-in imported [:pages-index page-id :objects shape-id])))))))

(t/deftest deleted-offloaded-file-is-fully-purged
  (let [storage (sto/resolve th/*system*)
        profile (th/create-profile* 1 {:is-active true})
        file    (create-file 1 profile)
        page-id (uuid/next)]

    (add-page-with-rect profile file page-id (uuid/next))

    (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
      (t/is (= 1 (get-in result [:by-type "revision" :rows]))))

    (let [rows     (db-rows (:id file))
          revision (first (filter #(= "revision" (:type %)) rows))
          ref-ids  (into #{} (keep :storage-object-id) rows)]
      (t/is (uuid? (:storage-object-id revision)))
      (t/is (nil? (:retained (fdata/decode-metadata (:metadata revision)))))
      (t/is (pos? (count ref-ids)))
      (t/is (every? some? (map #(sto/get-object storage %) ref-ids)))

      (let [out (th/command! {::th/type :delete-file
                              ::rpc/profile-id (:id profile)
                              :id (:id file)})]
        (t/is (nil? (:error out))))
      (th/run-pending-jobs)

      (t/testing "the retention deadline still protects the file and its blobs in trash"
        (t/is (zero? (:processed (th/run-task! :objects-gc {}))))
        (t/is (every? some? (map #(sto/get-object storage %) ref-ids))))

      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 8}))]
                  (th/run-task! :objects-gc {}))]
        (t/is (pos? (:processed res))))

      (t/testing "every file data row is gone"
        (t/is (empty? (db-rows (:id file))))
        (t/is (empty? (th/db-query :file-change {:file-id (:id file)})))
        (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false}))))

      ;; The touches above landed 8 days in the future, so the touched
      ;; collector needs a clock past them plus its deletion delay.
      (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:days 9}))]
                  (th/run-task! :storage-gc-touched {}))]
        (t/is (pos? (:delete res))))

      (t/testing "every referenced storage object is reclaimed"
        (let [objects (mapv #(sto/get-object storage %) ref-ids)]
          (t/is (every? nil? objects)))))))

(t/deftest file-gc-with-stale-revn-enqueues-nothing
  (let [profile (th/create-profile* 1)
        file    (create-file 1 profile)
        before  (db-rows (:id file))
        stale   (inc (or (:revn file) 0))]
    (t/is (not (th/run-legacy-file-gc {:file-id (:id file) :revn stale})))
    (th/run-pending-jobs)
    (t/testing "no offload job was enqueued"
      (t/is (empty? (th/db-query :job {:name "offload-file-data"}))))
    (t/testing "every row stays on hot storage"
      (let [after (db-rows (:id file))]
        (t/is (= (count before) (count after)))
        (t/is (every? #(= "db" (:backend %)) after))))))

(t/deftest concurrent-edit-and-offload-stay-coherent
  (let [profile  (th/create-profile* 1 {:is-active true})
        file     (create-file 1 profile)
        page-1   (uuid/next)
        shape-1  (uuid/next)
        page-2   (uuid/next)
        shape-2  (uuid/next)]
    (add-page-with-rect profile file page-1 shape-1)

    (let [locked  (promise)
          release (promise)
          holder  (future
                    (db/tx-run! th/*system*
                                (fn [{:keys [::db/conn]}]
                                  (db/exec-one! conn ["SELECT id FROM file WHERE id = ? FOR UPDATE" (:id file)])
                                  (deliver locked true)
                                  @release
                                  :held)))
          _       (t/is (= true (deref locked 10000 ::timeout)))
          updater (future
                    (add-page-with-rect profile file page-2 shape-2))]

      (try
        ;; Give the updater time to block on the held row lock.
        (th/sleep 500)
        (t/is (not (realized? updater)))

        (t/testing "offload skips while the row is locked"
          (let [result (th/run-task! :offload-file-data {:file-id (:id file)})]
            (t/is (= 0 (:offloaded result)))
            (t/is (= 1 (:skipped result)))))
        (finally
          (deliver release true)))

      (t/is (not= ::timeout (deref holder 10000 ::timeout)))
      (t/is (not= ::timeout (deref updater 30000 ::timeout))))

    (t/testing "the blocked edit won as a whole"
      (t/is (some? (get-in (get-file-data profile (:id file))
                           [:pages-index page-2 :objects shape-2]))))

    (t/testing "a later offload migrates the new bytes, never stale ones"
      (let [current (get-file-data profile (:id file))
            result  (th/run-task! :offload-file-data {:file-id (:id file)})]
        (t/is (pos? (:offloaded result)))
        (t/is (= current (get-file-data profile (:id file))))))))

(t/deftest partial-failure-leaves-reclaimable-orphans
  (let [profile (th/create-profile* 1)
        file    (create-file 1 profile)
        _       (t/is (>= (count (db-rows (:id file))) 2))
        calls   (volatile! 0)
        orphans (volatile! [])
        real-put @#'sto/put-object!
        mock    (fn [storage params]
                  (if (= (:file-id params) (:id file))
                    (let [n (vswap! calls inc)]
                      (if (= 1 n)
                        (let [object (real-put storage params)]
                          (vswap! orphans conj (:id object))
                          object)
                        (throw (ex-info "storage is down" {}))))
                    (real-put storage params)))]

    (with-redefs [sto/put-object! mock]
      (t/is (thrown? Exception
                     (th/run-task! :offload-file-data {:file-id (:id file)}))))

    (t/testing "the aborted file keeps every row on hot storage"
      (let [rows (db-rows (:id file))]
        (t/is (every? #(= "db" (:backend %)) rows))
        (t/is (every? some? (map :data rows)))))

    (t/testing "the orphaned blob is reclaimed once old enough"
      (t/is (= 1 (count @orphans)))
      (let [storage (sto/resolve th/*system*)]
        (t/is (some? (sto/get-object storage (first @orphans))))
        (let [res (binding [ct/*clock* (ct/fixed-clock (ct/in-future {:hours 3}))]
                    (th/run-task! :storage-gc-touched {}))]
          (t/is (pos? (:delete res))))
        (t/is (nil? (sto/get-object storage (first @orphans))))))))
