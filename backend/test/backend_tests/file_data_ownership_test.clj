;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.file-data-ownership-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.features.file-changes :as fchanges]
   [app.features.file-snapshots :as fsnap]
   [app.rpc :as-alias rpc]
   [app.tasks.file-history-gc :as history-gc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-file
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    [profile file]))

(defn- get-rows
  [table file-id]
  (th/db-query table {:file-id file-id} {::db/remove-deleted false}))

(t/deftest snapshot-pair-is-invisible-and-rolled-back-after-payload-write
  (let [[profile file] (create-file)
        file-id        (:id file)
        written        (promise)
        release        (promise)
        upsert         fdata/upsert!]
    (with-redefs [fdata/upsert!
                  (fn [cfg params]
                    (let [result (upsert cfg params)]
                      (when (= "snapshot" (:type params))
                        (deliver written (:id params))
                        (when (= ::timeout (deref release 15000 ::timeout))
                          (throw (ex-info "Timed out waiting for reader" {})))
                        (throw (ex-info "Abort snapshot" {})))
                      result))]
      (let [pending (future
                      (try
                        (db/tx-run! th/*system*
                                    (fn [cfg]
                                      (fsnap/create! cfg
                                                     (bfc/get-file cfg file-id :lock-for-update? true)
                                                     {:profile-id (:id profile) :created-by "user"})))
                        (catch Exception cause
                          cause)))]
        (try
          (let [id (deref written 10000 ::timeout)]
            (t/is (uuid? id))
            (when (uuid? id)
              (t/is (nil? (th/db-get :file-change {:file-id file-id :id id})))
              (t/is (nil? (th/db-get :file-data {:file-id file-id :id id})))))
          (finally
            (deliver release true)))
        (t/is (instance? Exception (deref pending 10000 ::timeout)))))
    (t/is (empty? (get-rows :file-change file-id)))
    (t/is (empty? (filter #(= "snapshot" (:type %)) (get-rows :file-data file-id))))))

(t/deftest failed-revision-payload-write-rolls-back-the-save
  (let [[profile file] (create-file)
        file-id        (:id file)
        main-before    (th/db-get :file-data {:file-id file-id :id file-id})
        fragments      (into #{} (map :id) (filter #(= "fragment" (:type %))
                                                   (get-rows :file-data file-id)))
        upsert         fdata/upsert!
        reached        (atom false)
        page-id        (first (get-in file [:data :pages]))
        params         {::th/type :update-file
                        ::rpc/profile-id (:id profile)
                        :id file-id
                        :revn 0
                        :vern 0
                        :session-id (uuid/next)
                        :features cfeat/supported-features
                        :changes [(th/add-rect-change page-id (uuid/next))]}]
    (with-redefs [cf/flags (disj cf/flags :auto-file-snapshot)
                  fdata/upsert! (fn [cfg params]
                                  (let [result (upsert cfg params)]
                                    (when (= "revision" (:type params))
                                      (reset! reached true)
                                      (throw (ex-info "Abort revision" {})))
                                    result))]
      (t/is (some? (:error (th/command! params)))))
    (t/is @reached)
    (t/is (= 0 (:revn (bfc/get-file th/*system* file-id))))
    (t/is (= (seq (:data main-before))
             (seq (:data (th/db-get :file-data {:file-id file-id :id file-id})))))
    (t/is (empty? (get-rows :file-change file-id)))
    (t/is (empty? (filter #(= "revision" (:type %)) (get-rows :file-data file-id))))
    (t/is (= fragments (into #{} (map :id) (filter #(= "fragment" (:type %))
                                                   (get-rows :file-data file-id)))))))

(t/deftest failure-after-main-write-rolls-back-the-whole-save
  (let [[profile file] (create-file)
        file-id        (:id file)
        before         (bfc/get-file th/*system* file-id :realize? true)
        fragment-ids   (into #{} (map :id) (filter #(= "fragment" (:type %))
                                                   (get-rows :file-data file-id)))
        update-file    bfc/update-file!
        reached        (atom false)]
    (with-redefs [cf/flags (disj cf/flags :auto-file-snapshot)
                  bfc/update-file!
                  (fn [cfg updated & opts]
                    (let [result (apply update-file cfg updated opts)]
                      (reset! reached true)
                      (throw (ex-info "Abort after main write" {:result result}))))]
      (t/is (some? (:error (th/command! {::th/type :update-file
                                         ::rpc/profile-id (:id profile)
                                         :id file-id
                                         :revn 0
                                         :vern 0
                                         :session-id (uuid/next)
                                         :features cfeat/supported-features
                                         :changes [(th/add-rect-change
                                                    (first (get-in before [:data :pages]))
                                                    (uuid/next))]})))))
    (t/is @reached)
    (let [after (bfc/get-file th/*system* file-id :realize? true)]
      (t/is (= (:revn before) (:revn after)))
      (t/is (= (:data before) (:data after))))
    (t/is (empty? (get-rows :file-change file-id)))
    (t/is (empty? (filter #(= "revision" (:type %)) (get-rows :file-data file-id))))
    (t/is (= fragment-ids (into #{} (map :id) (filter #(= "fragment" (:type %))
                                                      (get-rows :file-data file-id)))))))

(t/deftest history-gc-preserves-readable-fragments-with-expired-deadlines
  (let [[profile file] (create-file)
        file-id        (:id file)
        current        (bfc/get-file th/*system* file-id)
        snapshot       (db/tx-run! th/*system*
                                   (fn [cfg]
                                     (fsnap/create! cfg
                                                    (bfc/get-file cfg file-id :lock-for-update? true)
                                                    {:profile-id (:id profile) :created-by "user"})))
        fragment-ids   (fdata/get-used-pointer-ids (:data current))
        expired-at     (ct/inst "2020-01-01T00:00:00Z")
        expired-id     (uuid/next)]
    (t/is (seq fragment-ids))
    (doseq [id fragment-ids]
      (th/db-update! :file-data {:deleted-at expired-at} {:file-id file-id :id id}))
    (th/insert-history {:file-id file-id :id expired-id :revn 1
                        :kind fchanges/snapshot-kind :label "Expired"
                        :deleted-at expired-at})
    (t/is (= {:processed 1} (history-gc/execute-file-history-gc th/*system* {})))
    (t/is (nil? (th/db-get :file-change {:file-id file-id :id expired-id}
                           {::db/remove-deleted false})))
    (doseq [id fragment-ids]
      (t/is (= expired-at (:deleted-at (th/db-get :file-data {:file-id file-id :id id}
                                                  {::db/remove-deleted false})))))
    (let [live     (bfc/get-file th/*system* file-id :realize? true)
          retained (fsnap/get-snapshot th/*system* file-id (:id snapshot))]
      (t/is (= (:data live) (:data (fdata/realize th/*system* (assoc retained :id file-id))))))))
