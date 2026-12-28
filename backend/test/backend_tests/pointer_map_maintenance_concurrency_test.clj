;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.pointer-map-maintenance-concurrency-test
  (:require
   [app.binfile.common :as bfc]
   [app.common.features :as cfeat]
   [app.common.types.shape :as cts]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.fdata :as fdata]
   [app.rpc :as-alias rpc]
   [app.srepl.pointer-map-maintenance :as maintenance]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- await-result
  [value]
  (let [result (deref value 20000 ::timeout)]
    (when (= result ::timeout)
      (throw (ex-info "Timed out waiting for concurrent operation" {})))
    result))

(t/deftest save-survives-maintenance-timeout-and-retry
  (let [profile  (th/create-profile* 1)
        team     (th/create-team* 1 {:profile-id (:id profile)})
        project  (th/create-project* 1 {:profile-id (:id profile) :team-id (:id team)})
        file     (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})
        file-id  (:id file)
        shape-id (uuid/random)
        locked   (promise)
        release  (promise)
        claimed  (atom false)
        lock     db/xact-lock!]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (bfc/update-file! cfg (fdata/enable-pointer-map
                                         (bfc/get-file cfg file-id :migrate? false)))))
    (th/db-exec! ["UPDATE team SET features = array_append(array_remove(features, 'fdata/pointer-map'), 'fdata/pointer-map') WHERE id = ?"
                  (:id team)])
    (let [before      (bfc/get-file th/*system* file-id :migrate? false)
          before-data (:data (fdata/realize-pointers th/*system* before))
          page-id     (first (get-in before [:data :pages]))
          changes [{:type :add-obj
                    :page-id page-id
                    :id shape-id
                    :parent-id uuid/zero
                    :frame-id uuid/zero
                    :components-v2 true
                    :obj (cts/setup-shape {:id shape-id
                                           :name "concurrent edit"
                                           :frame-id uuid/zero
                                           :parent-id uuid/zero
                                           :type :rect})}]
          params  {::th/type :update-file-v2
                   ::rpc/profile-id (:id profile)
                   :id file-id
                   :session-id (uuid/random)
                   :revn (:revn before)
                   :vern (:vern before)
                   :features cfeat/supported-features
                   :commits [(th/editor-commit changes (:revn before))]}]
      (with-redefs [db/xact-lock!
                    (fn [conn id]
                      (let [pause (and (= id file-id)
                                       (compare-and-set! claimed false true))
                            result (lock conn id)]
                        (when pause
                          (deliver locked true)
                          (await-result release))
                        result))]
        (let [save (future (th/command! params))]
          (try
            (await-result locked)
            (let [failure (try
                            (maintenance/retire-pointer-maps th/*system*)
                            (catch java.sql.SQLException cause cause))]
              (t/is (instance? java.sql.SQLException failure))
              (when (instance? java.sql.SQLException failure)
                (t/is (= "55P03" (.getSQLState ^java.sql.SQLException failure)))))
            (let [file (bfc/get-file th/*system* file-id :migrate? false)
                  team (th/db-get :team {:id (:id team)})]
              (t/is (= (:revn before) (:revn file)))
              (t/is (= before-data (:data (fdata/realize-pointers th/*system* file))))
              (t/is (contains? (:features file) "fdata/pointer-map"))
              (t/is (contains? (set (.getArray ^java.sql.Array (:features team)))
                               "fdata/pointer-map"))
              (t/is (seq (fdata/get-used-pointer-ids (:data file)))))
            (deliver release true)
            (let [result (await-result save)]
              (t/is (nil? (:error result))))
            (let [result (maintenance/retire-pointer-maps th/*system*)
                  file   (bfc/get-file th/*system* file-id :migrate? false)
                  data   (:data (fdata/realize-pointers th/*system* file))]
              (t/is (= 1 (get-in result [:counts :materialized])))
              ;; The edit and the removal of the pointer feature are
              ;; separate transitions, even though the page stays equal.
              (t/is (= (+ 2 (:revn before)) (:revn file)))
              (t/is (= [0 (inc (:revn before)) (:revn file)]
                       (sort (map :revn (th/db-query :file-change {:file-id file-id :kind 2})))))
              (t/is (= "concurrent edit" (get-in data [:pages-index page-id :objects shape-id :name])))
              (t/is (= (get-in before-data [:pages-index page-id :objects uuid/zero :name])
                       (get-in data [:pages-index page-id :objects uuid/zero :name])))
              (t/is (not (contains? (:features file) "fdata/pointer-map")))
              (t/is (empty? (fdata/get-used-pointer-ids (:data file)))))
            (finally
              (deliver release true)
              (future-cancel save))))))))
