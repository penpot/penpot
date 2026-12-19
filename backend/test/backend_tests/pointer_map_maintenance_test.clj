;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.pointer-map-maintenance-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.files.migrations :as fmg]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-snapshots :as fsnap]
   [app.rpc :as-alias rpc]
   [app.srepl.pointer-map-maintenance :as maintenance]
   [app.util.pointer-map :as pmap]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-pointer-file
  ([] (create-pointer-file 1))
  ([n]
   (let [profile (th/create-profile* n)
         team    (th/create-team* n {:profile-id (:id profile)})
         project (th/create-project* n {:profile-id (:id profile) :team-id (:id team)})
         file    (th/create-file* n {:profile-id (:id profile) :project-id (:id project)})
         id      (:id file)]
     (db/tx-run! th/*system*
                 (fn [cfg]
                   (bfc/update-file! cfg (-> (bfc/get-file cfg id :migrate? false)
                                             (fdata/enable-pointer-map)))))
     id)))

(defn- get-file
  [id]
  (bfc/get-file th/*system* id :migrate? false :include-deleted? true))

(defn- create-snapshot
  [file-id opts]
  (db/tx-run! th/*system*
              (fn [cfg]
                (fsnap/create! cfg
                               (bfc/get-file cfg file-id :migrate? false :lock-for-update? true)
                               opts))))

(defn- materialize-file
  [id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (@#'maintenance/materialize-file cfg id))))

(defn- create-pointer-snapshot
  []
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        id      (:id file)]
    (db/tx-run! th/*system*
                #(bfc/update-file! % (fdata/enable-pointer-map
                                      (bfc/get-file % id :migrate? false))))
    {:file-id id
     :profile-id (:id profile)
     :snapshot-id (:id (create-snapshot id {:profile-id (:id profile) :created-by "user"}))}))

(defn- get-snapshot-data
  [file-id snapshot-id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (fsnap/reduce-snapshots cfg file-id
                                        (filter #(= snapshot-id (:id %)))
                                        (fn
                                          ([result] result)
                                          ([_ snapshot] (fdata/realize-pointers cfg snapshot)))
                                        nil))))

(t/deftest materializes-and-removes-feature
  (let [id       (create-pointer-file)
        expected (:data (fdata/realize-pointers th/*system* (get-file id)))]
    (t/is (= :materialized (materialize-file id)))
    (let [file (get-file id)]
      (t/is (= expected (:data file)))
      (t/is (not (contains? (:features file) "fdata/pointer-map")))
      (t/is (empty? (fdata/get-used-pointer-ids (:data file)))))
    (t/is (= :unchanged (materialize-file id)))))

(t/deftest materializes-file-without-recorded-migrations
  (let [id       (create-pointer-file)
        file     (get-file id)
        expected (fmg/generate-migrations-from-version (:version file))]
    (th/db-delete! :file-migration {:file-id id})
    (t/is (= :materialized (materialize-file id)))
    (t/is (= expected (:migrations (get-file id))))))

(t/deftest removes-legacy-feature-name-220
  (let [id (create-pointer-file)]
    (t/is (= :materialized (materialize-file id)))
    (th/db-exec! ["UPDATE file SET features = array_append(features, 'storage/pointer-map') WHERE id = ?" id])
    (t/is (= :materialized (materialize-file id)))
    (t/is (not (contains? (:features (get-file id)) "storage/pointer-map")))
    (t/is (= :unchanged (materialize-file id)))))

(t/deftest failure-rolls-back-file-and-feature
  (let [id     (create-pointer-file)
        update bfc/update-file!]
    (t/is (thrown? Exception
                   (with-redefs [bfc/update-file! (fn [& args]
                                                    (apply update args)
                                                    (throw (ex-info "failure" {})))]
                     (materialize-file id))))
    (let [file (get-file id)]
      (t/is (contains? (:features file) "fdata/pointer-map"))
      (t/is (seq (fdata/get-used-pointer-ids (:data file)))))))

(t/deftest materializes-legacy-pointers-without-file-id
  (let [id (create-pointer-file)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [file   (bfc/get-file cfg id :migrate? false)
                        legacy (fn [value]
                                 (if (pmap/pointer-map? value)
                                   (pmap/create (pmap/get-id value) {})
                                   value))
                        data   (fdata/process-pointers (:data file) legacy)]
                    (bfc/update-file! cfg (-> file
                                              (assoc :data data)
                                              (update :features disj "fdata/objects-map"))))))
    (t/is (= :materialized (materialize-file id)))
    (t/is (empty? (fdata/get-used-pointer-ids (:data (get-file id)))))))

(t/deftest skips-deleted-file-without-restoring-it
  (let [id      (create-pointer-file)
        deleted (ct/in-past {:days 1})]
    (th/db-update! :file {:deleted-at deleted} {:id id})
    (th/db-update! :file-data {:deleted-at deleted} {:id id :file-id id})
    (let [before (:deleted-at (db/get th/*pool* :file-data {:file-id id :id id}
                                      {::db/remove-deleted false ::db/check-deleted false}))]
      (t/is (= :skipped (materialize-file id)))
      (t/is (some? (:deleted-at (get-file id))))
      (t/is (= before (:deleted-at (db/get th/*pool* :file-data {:file-id id :id id}
                                           {::db/remove-deleted false ::db/check-deleted false})))))
    (t/is (contains? (:features (get-file id)) "fdata/pointer-map"))
    (t/is (seq (fdata/get-used-pointer-ids (:data (get-file id)))))))

(t/deftest missing-file-raises-with-file-id
  (let [id (uuid/next)
        error (try
                (materialize-file id)
                (catch clojure.lang.ExceptionInfo cause cause))]
    (t/is (= id (:file-id (ex-data error))))))

(t/deftest rollback-only-pass-reports-transaction-result
  (let [id (create-pointer-file)
        team-id (:team-id (th/db-get :project {:id (:project-id (th/db-get :file {:id id}))}))]
    (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map'] WHERE id = ?" team-id])
    (let [result (maintenance/retire-pointer-maps (assoc th/*system* ::db/rollback true))]
      (t/is (true? (:rollback-only result)))
      (t/is (= 1 (get-in result [:counts :materialized])))
      (t/is (= {:teams 0 :files 0} (:remaining result))))
    (t/is (contains? (:features (get-file id)) "fdata/pointer-map"))
    (t/is (contains? (set (.getArray ^java.sql.Array (:features (th/db-get :team {:id team-id})))) "fdata/pointer-map"))))

(t/deftest pass-joins-caller-transaction
  (let [id (create-pointer-file)]
    (db/tx-run! (assoc th/*system* ::db/rollback true)
                (fn [cfg]
                  (let [result (maintenance/retire-pointer-maps cfg)]
                    (t/is (false? (:rollback-only result)))
                    (t/is (= 1 (get-in result [:counts :materialized]))))))
    (t/is (contains? (:features (get-file id)) "fdata/pointer-map"))))

(t/deftest lock-timeout-is-local-to-the-transaction
  (db/run! th/*system*
           (fn [cfg]
             (let [before (:lock-timeout (db/exec-one! cfg ["SHOW lock_timeout"]))]
               (db/tx-run! cfg
                           (fn [cfg]
                             (maintenance/retire-pointer-maps cfg)
                             (t/is (= "3s" (:lock-timeout (db/exec-one! cfg ["SHOW lock_timeout"]))))))
               (t/is (= before (:lock-timeout (db/exec-one! cfg ["SHOW lock_timeout"]))))))))

(t/deftest materializing-storage-data-touches-the-replaced-object
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [id       (create-pointer-file)
          previous (:storage-object-id (th/db-get :file-data {:file-id id :id id}))
          expected (db/run! th/*system*
                            (fn [cfg]
                              (:data (fdata/realize-pointers cfg (bfc/get-file cfg id :migrate? false)))))]
      (th/db-update! :storage-object {:touched-at nil} {:id previous})
      (t/is (= :materialized (materialize-file id)))
      (let [current (:storage-object-id (th/db-get :file-data {:file-id id :id id}))]
        (t/is (uuid? previous))
        (t/is (uuid? current))
        (t/is (not= previous current))
        (t/is (some? (:touched-at (th/db-get :storage-object {:id previous}))))
        (t/is (= expected (:data (get-file id))))
        (t/is (= :unchanged (materialize-file id)))))))

(t/deftest rollback-preserves-storage-reference-and-touch
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [id (create-pointer-file)
          previous (:storage-object-id (th/db-get :file-data {:file-id id :id id}))]
      (th/db-update! :storage-object {:touched-at nil} {:id previous})
      (let [result (maintenance/retire-pointer-maps (assoc th/*system* ::db/rollback true))]
        (t/is (true? (:rollback-only result)))
        (t/is (= 1 (get-in result [:counts :materialized]))))
      (t/is (= previous (:storage-object-id (th/db-get :file-data {:file-id id :id id}))))
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id previous}))))
      (t/is (seq (fdata/get-used-pointer-ids (:data (get-file id))))))))

(t/deftest pass-rolls-back-on-contended-file-row
  (let [ids (mapv :id (th/db-exec! ["SELECT id FROM file WHERE id IN (?, ?) ORDER BY id"
                                    (create-pointer-file) (create-pointer-file 2)]))
        locked (promise)
        release (promise)
        writer (future
                 (db/tx-run! th/*system*
                             (fn [cfg]
                               (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" (second ids)])
                               (deliver locked true)
                               (deref release 30000 nil))))]
    (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map']"])
    (try
      (t/is (= true (deref locked 10000 nil)))
      (let [worker (future
                     (try
                       (maintenance/retire-pointer-maps th/*system*)
                       (catch java.sql.SQLException cause cause)))
            result (deref worker 10000 ::timeout)]
        (t/is (instance? java.sql.SQLException result))
        (when (instance? java.sql.SQLException result)
          (t/is (= "55P03" (.getSQLState ^java.sql.SQLException result))))
        (deliver release true)
        (t/is (not= ::timeout (deref writer 10000 ::timeout)))
        (t/is (not= ::timeout (deref worker 10000 ::timeout))))
      (t/is (every? #(contains? (:features (get-file %)) "fdata/pointer-map") ids))
      (t/is (every? #(seq (fdata/get-used-pointer-ids (:data (get-file %)))) ids))
      (t/is (= (:n (th/db-exec-one! ["SELECT count(*) AS n FROM team"]))
               (:n (th/db-exec-one! ["SELECT count(*) AS n FROM team WHERE features @> ARRAY['fdata/pointer-map']"]))))
      (finally (deliver release true)))))

(t/deftest pass-aborts-on-contended-advisory-lock
  (let [id (create-pointer-file)
        team-id (:team-id (th/db-get :project {:id (:project-id (th/db-get :file {:id id}))}))
        _ (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map'] WHERE id = ?" team-id])
        locked (promise)
        release (promise)
        writer (future
                 (db/tx-run! th/*system*
                             (fn [cfg]
                               (db/xact-lock! cfg id)
                               (deliver locked true)
                               (deref release 30000 nil))))]
    (try
      (t/is (= true (deref locked 10000 nil)))
      (let [worker (future
                     (try
                       (maintenance/retire-pointer-maps th/*system*)
                       (catch java.sql.SQLException cause cause)))
            result (deref worker 10000 ::timeout)]
        (t/is (instance? java.sql.SQLException result))
        (when (instance? java.sql.SQLException result)
          (t/is (= "55P03" (.getSQLState ^java.sql.SQLException result))))
        (deliver release true)
        (t/is (not= ::timeout (deref writer 10000 ::timeout)))
        (t/is (not= ::timeout (deref worker 10000 ::timeout))))
      (t/is (contains? (:features (get-file id)) "fdata/pointer-map"))
      (t/is (contains? (set (.getArray ^java.sql.Array (:features (th/db-get :team {:id team-id})))) "fdata/pointer-map"))
      (finally (deliver release true)))))

(defn- wait-for-blocked
  [pid]
  (let [deadline (+ (System/nanoTime) 2000000000)]
    (loop []
      (cond
        (:blocked (th/db-exec-one! ["SELECT cardinality(pg_blocking_pids(?)) > 0 AS blocked" pid])) true
        (< (System/nanoTime) deadline) (do (Thread/sleep 5) (recur))
        :else false))))

(defn- pass-after-lock-release
  [lock-type]
  (let [id (create-pointer-file)
        team-id (:team-id (th/db-get :project {:id (:project-id (th/db-get :file {:id id}))}))
        locked (promise)
        release (promise)
        pid (promise)
        _ (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map'] WHERE id = ?" team-id])
        writer (future
                 (db/tx-run! th/*system*
                             (fn [cfg]
                               (case lock-type
                                 :advisory (db/xact-lock! cfg id)
                                 :team (db/exec-one! cfg ["SELECT id FROM team WHERE id = ? FOR UPDATE" team-id])
                                 :file (db/exec-one! cfg ["SELECT id FROM file WHERE id = ? FOR UPDATE" id]))
                               (deliver locked true)
                               (deref release 10000 nil))))]
    (try
      (t/is (= true (deref locked 10000 nil)))
      (let [worker (future
                     (try
                       (db/tx-run! th/*system*
                                   (fn [cfg]
                                     (deliver pid (:pid (db/exec-one! cfg ["SELECT pg_backend_pid() AS pid"])))
                                     (maintenance/retire-pointer-maps cfg)))
                       (catch Exception cause cause)))
            worker-pid (deref pid 10000 nil)]
        (t/is (some? worker-pid))
        (when worker-pid
          (t/is (wait-for-blocked worker-pid)))
        (deliver release true)
        (t/is (not= ::timeout (deref writer 10000 ::timeout)))
        (let [result (deref worker 10000 ::timeout)]
          (t/is (= 1 (get-in result [:counts :materialized]))))
        (t/is (not (contains? (:features (get-file id)) "fdata/pointer-map"))))
      (finally
        (deliver release true)))))

(t/deftest pass-waits-for-advisory-lock-release
  (pass-after-lock-release :advisory))

(t/deftest pass-waits-for-team-lock-release
  (pass-after-lock-release :team))

(t/deftest pass-waits-for-file-lock-release
  (pass-after-lock-release :file))

(t/deftest pass-aborts-on-contended-team-row
  (let [id (create-pointer-file)
        team-id (:team-id (th/db-get :project {:id (:project-id (th/db-get :file {:id id}))}))
        _ (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map'] WHERE id = ?" team-id])
        locked (promise)
        release (promise)
        writer (future
                 (db/tx-run! th/*system*
                             (fn [cfg]
                               (db/exec-one! cfg ["SELECT id FROM team WHERE id = ? FOR UPDATE" team-id])
                               (deliver locked true)
                               (deref release 30000 nil))))]
    (try
      (t/is (= true (deref locked 10000 nil)))
      (let [worker (future
                     (try
                       (maintenance/retire-pointer-maps th/*system*)
                       (catch java.sql.SQLException cause cause)))
            result (deref worker 10000 ::timeout)]
        (t/is (instance? java.sql.SQLException result))
        (when (instance? java.sql.SQLException result)
          (t/is (= "55P03" (.getSQLState ^java.sql.SQLException result))))
        (deliver release true)
        (t/is (not= ::timeout (deref writer 10000 ::timeout)))
        (t/is (not= ::timeout (deref worker 10000 ::timeout))))
      (t/is (contains? (:features (get-file id)) "fdata/pointer-map"))
      (t/is (contains? (set (.getArray ^java.sql.Array (:features (th/db-get :team {:id team-id})))) "fdata/pointer-map"))
      (finally (deliver release true)))))

(t/deftest pass-removes-only-pointer-features-and-is-idempotent
  (let [id (create-pointer-file)
        team-id (:team-id (th/db-get :project {:id (:project-id (th/db-get :file {:id id}))}))]
    (th/db-exec! ["UPDATE team SET features = ARRAY[]::text[]"])
    (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map', 'storage/pointer-map', 'other'] WHERE id = ?" team-id])
    (th/db-exec! ["UPDATE file SET features = array_append(features, 'other') WHERE id = ?" id])
    (let [result (maintenance/retire-pointer-maps th/*system*)]
      (t/is (= 1 (:teams-updated result)))
      (t/is (= 1 (:selected result)))
      (t/is (false? (:rollback-only result)))
      (t/is (= 1 (get-in result [:counts :materialized])))
      (t/is (= {:teams 0 :files 0} (:remaining result)))
      (t/is (= #{:materialized :unchanged :skipped} (set (keys (:counts result)))))
      (t/is (not (contains? result :errors)))
      (t/is (= #{"other"} (set (.getArray ^java.sql.Array (:features (th/db-get :team {:id team-id}))))))
      (t/is (contains? (:features (get-file id)) "other")))
    (let [result (maintenance/retire-pointer-maps th/*system*)]
      (t/is (= 0 (:teams-updated result) (:selected result)))
      (t/is (= {:teams 0 :files 0} (:remaining result))))))

(t/deftest pass-skips-soft-deleted-files
  (let [id      (create-pointer-file)
        deleted (ct/in-past {:days 1})]
    (th/db-update! :file {:deleted-at deleted} {:id id})
    (th/db-update! :file-data {:deleted-at deleted} {:id id :file-id id})
    (t/is (= :skipped (materialize-file id)))
    (let [result (maintenance/retire-pointer-maps th/*system*)
          file   (get-file id)]
      (t/is (= 0 (:selected result)))
      (t/is (= {:materialized 0 :unchanged 0 :skipped 0} (:counts result)))
      (t/is (= {:teams 0 :files 0} (:remaining result)))
      (t/is (contains? (:features file) "fdata/pointer-map"))
      (t/is (seq (fdata/get-used-pointer-ids (:data file)))))))

(t/deftest pass-rolls-back-teams-and-all-files-on-later-failure
  (let [first-id (create-pointer-file)
        second-id (create-pointer-file 2)
        ids (mapv :id (th/db-exec! ["SELECT id FROM file WHERE id IN (?, ?) ORDER BY id" first-id second-id]))
        update bfc/update-file!]
    (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map']"])
    (t/is (thrown-with-msg? Exception #"broken"
                            (with-redefs [bfc/update-file! (fn [cfg file & args]
                                                             (let [result (apply update cfg file args)]
                                                               (when (= (:id file) (second ids))
                                                                 (throw (ex-info "broken" {})))
                                                               result))]
                              (maintenance/retire-pointer-maps th/*system*))))
    (t/is (every? #(contains? (:features (get-file %)) "fdata/pointer-map") ids))
    (t/is (every? #(seq (fdata/get-used-pointer-ids (:data (get-file %)))) ids))
    (t/is (= (:n (th/db-exec-one! ["SELECT count(*) AS n FROM team"])) (:n (th/db-exec-one! ["SELECT count(*) AS n FROM team WHERE features @> ARRAY['fdata/pointer-map']"]))))))

(t/deftest pass-rolls-back-on-missing-selected-file
  (let [ids (mapv :id (th/db-exec! ["SELECT id FROM file WHERE id IN (?, ?) ORDER BY id"
                                    (create-pointer-file) (create-pointer-file 2)]))
        get-original bfc/get-file]
    (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map']"])
    (let [error (try
                  (with-redefs [bfc/get-file (fn [cfg id & opts]
                                               (when-not (= id (second ids))
                                                 (apply get-original cfg id opts)))]
                    (maintenance/retire-pointer-maps th/*system*))
                  (catch clojure.lang.ExceptionInfo cause cause))]
      (t/is (= (second ids) (:file-id (ex-data error)))))
    (t/is (every? #(contains? (:features (get-file %)) "fdata/pointer-map") ids))
    (t/is (every? #(seq (fdata/get-used-pointer-ids (:data (get-file %)))) ids))
    (t/is (= (:n (th/db-exec-one! ["SELECT count(*) AS n FROM team"]))
             (:n (th/db-exec-one! ["SELECT count(*) AS n FROM team WHERE features @> ARRAY['fdata/pointer-map']"]))))))

(t/deftest snapshot-remains-readable-and-restorable-after-retirement
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        id       (:id file)
        team-id  (:default-team-id profile)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/update-file! cfg (fdata/enable-pointer-map
                                         (bfc/get-file cfg id :migrate? false)))))
    (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map'] WHERE id = ?" team-id])
    (let [original  (get-file id)
          expected  (:data (fdata/realize-pointers th/*system* original))
          snapshot  (create-snapshot id {:profile-id (:id profile)})
          snap-id   (:id snapshot)
          pointers  (fdata/get-used-pointer-ids (:data (fsnap/get-snapshot th/*system* id snap-id)))]
      (t/is (seq pointers))
      (binding [cf/flags (disj cf/flags :feature-fdata-pointer-map)]
        (with-redefs [cfeat/get-enabled-features
                      (constantly (disj cfeat/supported-features "fdata/pointer-map" "storage/pointer-map"))]
          (maintenance/retire-pointer-maps th/*system*)
          (t/is (not (contains? (set (.getArray ^java.sql.Array (:features (th/db-get :team {:id team-id}))))
                                "fdata/pointer-map")))
          (let [preview (th/command! {::th/type :get-file-snapshot
                                      ::rpc/profile-id (:id profile)
                                      :file-id id
                                      :id snap-id
                                      :features cfeat/supported-features})]
            (t/is (nil? (:error preview)))
            (t/is (= expected (get-in preview [:result :data]))))
          (t/is (empty? (fdata/get-used-pointer-ids
                         (:data (fsnap/get-snapshot th/*system* id snap-id)))))
          (db/tx-run! th/*system*
                      (fn [cfg]
                        (bfc/update-file! cfg (assoc-in (bfc/get-file cfg id :migrate? false)
                                                        [:data :options :background] "changed"))))
          (t/is (not= expected (:data (get-file id))))
          (db/tx-run! th/*system* #(fsnap/restore! % id snap-id))
          (let [restored (get-file id)]
            (t/is (= expected (:data restored)))
            (t/is (empty? (fdata/get-used-pointer-ids (:data restored))))
            (t/is (not (contains? (:features restored) "fdata/pointer-map")))))))))

(t/deftest snapshot-promotion-after-maintenance-read-preserves-deletion-state
  (let [profile  (th/create-profile* 1)
        file     (th/create-file* 1 {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})
        id       (:id file)
        _        (db/tx-run! th/*system*
                             #(bfc/update-file! % (fdata/enable-pointer-map
                                                   (bfc/get-file % id :migrate? false))))
        snapshot (create-snapshot id {:profile-id (:id profile)})
        snap-id  (:id snapshot)
        read     (promise)
        release  (promise)
        realize  fdata/realize-pointers]
    (try
      (with-redefs [fdata/realize-pointers
                    (fn [cfg item]
                      (when (= snap-id (:id item))
                        (deliver read true)
                        (deref release 10000 nil))
                      (realize cfg item))]
        (let [worker (future (maintenance/retire-pointer-maps th/*system*))]
          (t/is (= true (deref read 10000 nil)))
          (db/tx-run! th/*system*
                      #(fsnap/update! % {:id snap-id :file-id id :label "Permanent"}))
          (deliver release true)
          (t/is (map? (deref worker 10000 ::timeout)))))
      (let [row (db/get th/*pool* :file-data {:file-id id :id snap-id}
                        {::db/remove-deleted false ::db/check-deleted false})
            change (db/get th/*pool* :file-change {:file-id id :id snap-id}
                           {::db/remove-deleted false ::db/check-deleted false})]
        (t/is (nil? (:deleted-at row)))
        (t/is (nil? (:deleted-at change)))
        (t/is (some? (fsnap/get-snapshot th/*system* id snap-id))))
      (finally (deliver release true)))))

(t/deftest materializes-deleted-snapshot-without-changing-deletion-date
  (let [{:keys [file-id snapshot-id]} (create-pointer-snapshot)
        deleted (ct/in-past {:days 1})]
    (th/db-update! :file-change {:deleted-at deleted} {:file-id file-id :id snapshot-id})
    (th/db-update! :file-data {:deleted-at deleted} {:file-id file-id :id snapshot-id})
    (let [before (get-snapshot-data file-id snapshot-id)
          date   (:deleted-at (db/get th/*pool* :file-data {:file-id file-id :id snapshot-id}
                                      {::db/remove-deleted false ::db/check-deleted false}))]
      (maintenance/retire-pointer-maps th/*system*)
      (let [row (db/get th/*pool* :file-data {:file-id file-id :id snapshot-id}
                        {::db/remove-deleted false ::db/check-deleted false})]
        (t/is (= date (:deleted-at row)))
        (t/is (= (:data before) (:data (get-snapshot-data file-id snapshot-id))))
        (t/is (empty? (fdata/get-used-pointer-ids
                       (:data (db/tx-run! th/*system*
                                          #(fsnap/reduce-snapshots % file-id
                                                                   (filter (fn [snap] (= snapshot-id (:id snap))))
                                                                   (completing (fn [_ snap] snap))
                                                                   nil))))))))))

(t/deftest snapshot-promotion-waits-for-maintenance-write
  (let [{:keys [file-id snapshot-id]} (create-pointer-snapshot)
        ready   (promise)
        release (promise)
        started (promise)
        upsert  fdata/upsert!]
    (try
      (with-redefs [fdata/upsert!
                    (fn [cfg params & opts]
                      (when (= snapshot-id (:id params))
                        (deliver ready true)
                        (deref release 10000 nil))
                      (apply upsert cfg params opts))]
        (let [worker (future (maintenance/retire-pointer-maps th/*system*))]
          (t/is (= true (deref ready 10000 nil)))
          (let [promotion (future
                            (deliver started true)
                            (db/tx-run! th/*system*
                                        #(fsnap/update! % {:id snapshot-id
                                                           :file-id file-id
                                                           :label "Permanent"})))]
            (t/is (= true (deref started 10000 nil)))
            (t/is (= ::waiting (deref promotion 200 ::waiting)))
            (deliver release true)
            (t/is (map? (deref worker 10000 ::timeout)))
            (t/is (true? (deref promotion 10000 ::timeout))))))
      (let [row (th/db-get :file-data {:file-id file-id :id snapshot-id})
            change (th/db-get :file-change {:file-id file-id :id snapshot-id})]
        (t/is (nil? (:deleted-at row)))
        (t/is (nil? (:deleted-at change)))
        (t/is (some? (get-snapshot-data file-id snapshot-id))))
      (finally (deliver release true)))))

(t/deftest materializes-storage-snapshot-and-touches-previous-object
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id snapshot-id]} (create-pointer-snapshot)
          before   (get-snapshot-data file-id snapshot-id)
          previous (:storage-object-id (th/db-get :file-data {:file-id file-id :id snapshot-id}))]
      (th/db-update! :storage-object {:touched-at nil} {:id previous})
      (maintenance/retire-pointer-maps th/*system*)
      (let [row (th/db-get :file-data {:file-id file-id :id snapshot-id})]
        (t/is (uuid? previous))
        (t/is (uuid? (:storage-object-id row)))
        (t/is (not= previous (:storage-object-id row)))
        (t/is (some? (:touched-at (th/db-get :storage-object {:id previous}))))
        (t/is (= (:data before) (:data (get-snapshot-data file-id snapshot-id))))))))

(t/deftest failure-after-snapshot-write-rolls-back-storage-reference
  (with-redefs [cf/get (th/config-get-mock {:file-data-backend "storage"})]
    (let [{:keys [file-id snapshot-id]} (create-pointer-snapshot)
          previous (:storage-object-id (th/db-get :file-data {:file-id file-id :id snapshot-id}))
          before   (get-snapshot-data file-id snapshot-id)
          team-id  (:team-id (th/db-get :project {:id (:project-id (th/db-get :file {:id file-id}))}))
          update   bfc/update-file!]
      (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map'] WHERE id = ?" team-id])
      (th/db-update! :storage-object {:touched-at nil} {:id previous})
      (t/is (thrown? Exception
                     (with-redefs [bfc/update-file! (fn [& args]
                                                      (apply update args)
                                                      (throw (ex-info "failure" {})))]
                       (maintenance/retire-pointer-maps th/*system*))))
      (t/is (= previous (:storage-object-id (th/db-get :file-data {:file-id file-id :id snapshot-id}))))
      (t/is (nil? (:touched-at (th/db-get :storage-object {:id previous}))))
      (t/is (= (:data before) (:data (get-snapshot-data file-id snapshot-id))))
      (t/is (contains? (:features (get-file file-id)) "fdata/pointer-map"))
      (t/is (contains? (set (.getArray ^java.sql.Array (:features (th/db-get :team {:id team-id}))))
                       "fdata/pointer-map")))))

(t/deftest snapshots-of-unmarked-files-remain-unchanged
  (let [{:keys [file-id snapshot-id]} (create-pointer-snapshot)
        before (:data (th/db-get :file-data {:file-id file-id :id snapshot-id}))]
    (th/db-exec! ["UPDATE file SET features = array_remove(features, 'fdata/pointer-map') WHERE id = ?" file-id])
    (maintenance/retire-pointer-maps th/*system*)
    (t/is (= (vec before) (vec (:data (th/db-get :file-data {:file-id file-id :id snapshot-id})))))
    (t/is (zero? (:selected (maintenance/retire-pointer-maps th/*system*))))))

(t/deftest missing-snapshot-data-aborts-retirement
  (let [{:keys [file-id snapshot-id]} (create-pointer-snapshot)]
    (th/db-exec! ["UPDATE file_change c SET data = d.data FROM file_data d WHERE c.file_id = ? AND c.id = ? AND d.file_id = c.file_id AND d.id = c.id" file-id snapshot-id])
    (th/db-delete! :file-data {:file-id file-id :id snapshot-id})
    (let [error (try
                  (maintenance/retire-pointer-maps th/*system*)
                  (catch clojure.lang.ExceptionInfo cause cause))]
      (t/is (= :snapshot-data-missing (:code (ex-data error))))
      (t/is (contains? (:features (get-file file-id)) "fdata/pointer-map"))
      (t/is (nil? (th/db-get :file-data {:file-id file-id :id snapshot-id}))))))

(t/deftest missing-fragment-rolls-back-the-entire-pass
  (let [ids (mapv :id (th/db-exec! ["SELECT id FROM file WHERE id IN (?, ?) ORDER BY id"
                                    (create-pointer-file) (create-pointer-file 2)]))
        good-id (first ids)
        broken-id (second ids)
        good-data (:data (fdata/realize-pointers th/*system* (get-file good-id)))
        broken-pointers (fdata/get-used-pointer-ids (:data (get-file broken-id)))
        missing-id (first broken-pointers)]
    (t/is (seq broken-pointers))
    (th/db-exec! ["UPDATE team SET features = ARRAY['fdata/pointer-map', 'other']"])
    (th/db-delete! :file-data {:file-id broken-id :id missing-id :type "fragment"})
    (let [before-main (into {} (map (fn [id]
                                      [id (vec (:data (th/db-get :file-data {:file-id id :id id})))])
                                    ids))
          before-teams (mapv #(update % :features db/decode-pgarray #{})
                             (th/db-exec! ["SELECT id, features FROM team ORDER BY id"]))
          error (try
                  (maintenance/retire-pointer-maps th/*system*)
                  (catch clojure.lang.ExceptionInfo cause cause))]
      (t/is (= :fragment-not-found (:code (ex-data error))))
      (t/is (= missing-id (:fragment-id (ex-data error))))
      (t/is (= before-teams
               (mapv #(update % :features db/decode-pgarray #{})
                     (th/db-exec! ["SELECT id, features FROM team ORDER BY id"]))))
      (t/is (= before-main
               (into {} (map (fn [id]
                               [id (vec (:data (th/db-get :file-data {:file-id id :id id})))])
                             ids))))
      (t/is (every? #(contains? (:features (get-file %)) "fdata/pointer-map") ids))
      (t/is (= good-data (:data (fdata/realize-pointers th/*system* (get-file good-id)))))
      (t/is (= broken-pointers (fdata/get-used-pointer-ids (:data (get-file broken-id)))))
      (t/is (nil? (th/db-get :file-data {:file-id broken-id :id missing-id :type "fragment"}))))))

(t/deftest retirement-skips-deleted-file-without-changing-metadata-or-dates
  (let [id (create-pointer-file)
        created (ct/in-past {:days 10})
        modified (ct/in-past {:days 5})
        deleted (ct/in-past {:days 1})]
    (th/db-update! :file {:revn 42 :vern 17 :created-at created
                          :modified-at modified :deleted-at deleted} {:id id})
    (th/db-update! :file-data {:created-at created :modified-at modified :deleted-at deleted}
                   {:file-id id :id id})
    (th/db-exec! ["UPDATE file SET features = array_append(array_append(features, 'storage/pointer-map'), 'other') WHERE id = ?" id])
    (let [before-file (select-keys (get-file id) [:revn :vern :version :migrations
                                                  :created-at :modified-at :deleted-at :features])
          before-features (db/decode-pgarray (:features (th/db-get :file {:id id} {::db/remove-deleted false})) #{})
          before-data (select-keys (db/get th/*pool* :file-data {:file-id id :id id}
                                           {::db/remove-deleted false ::db/check-deleted false})
                                   [:created-at :modified-at :deleted-at])]
      (t/is (seq (:migrations before-file)))
      (t/is (contains? before-features "fdata/pointer-map"))
      (t/is (contains? before-features "storage/pointer-map"))
      (maintenance/retire-pointer-maps th/*system*)
      (t/is (= before-file
               (select-keys (get-file id) (keys before-file))))
      (t/is (= before-features
               (db/decode-pgarray (:features (th/db-get :file {:id id} {::db/remove-deleted false})) #{})))
      (t/is (contains? (:features (get-file id)) "other"))
      (t/is (= before-data
               (select-keys (db/get th/*pool* :file-data {:file-id id :id id}
                                    {::db/remove-deleted false ::db/check-deleted false})
                            (keys before-data))))
      (t/is (seq (fdata/get-used-pointer-ids (:data (get-file id))))))))
