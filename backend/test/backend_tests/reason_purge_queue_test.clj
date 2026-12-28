;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.reason-purge-queue-test
  (:require
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.migrations :as migrations]
   [app.tasks.purge-queue :as queue]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-params
  [profile]
  (let [id (:default-project-id profile)]
    {:project-id id :reason {:version 1 :root {:type :project :id id}}}))

(defn- schedule
  [parent child params]
  (db/tx-run! th/*system* #(queue/schedule-reason-children % parent child params)))

(defn- get-child-params
  [job]
  (let [job-def (jobs/get-job-def (jobs/get-defs th/*system*) (:name job))]
    (jobs/decode-params job-def (:params job))))

(t/deftest migrations-keep-the-historical-child-and-continuation-tables
  (let [names (mapv :name migrations/migrations)
        index #(.indexOf names %)]
    (t/is (< -1 (index "0171-add-job-ownership")
             (index "0172-add-purge-continuations")
             (index "0173-add-reason-purge-scan-cursors")))))

(t/deftest different-reasons-share-the-active-target-without-changing-the-payload
  (let [profile (th/create-profile* 1)
        params  (get-params profile)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile) :project-id (:project-id params)}))
        team-id (:default-team-id profile)
        other   (assoc params :team-id team-id :reason {:version 1 :root {:type :team :id team-id}})]
    (t/is (= {:admitted 1} (schedule :project :file params)))
    (let [job (first (th/db-query :job {:name "purge-file"}))]
      (t/is (= "postgres/cron" (:queue job)))
      (t/is (= {:admitted 0} (schedule :project :file other)))
      (t/is (= (assoc params :file-id file-id)
               (get-child-params (th/db-get :job {:id (:id job)}))))
      (th/db-update! :job {:status "aborted"} {:id (:id job)}))
    (t/is (= {:admitted 1} (schedule :project :file other)))
    (t/is (= (assoc other :file-id file-id)
             (get-child-params (th/db-get :job {:name "purge-file" :status "new"}))))))

(t/deftest child-jobs-roll-back-with-the-callers-transaction
  (let [profile (th/create-profile* 1)
        params  (get-params profile)]
    (th/create-file* 1 {:profile-id (:id profile) :project-id (:project-id params)})
    (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"rollback"
                            (db/tx-run! th/*system*
                                        (fn [cfg]
                                          (queue/schedule-reason-children cfg :project :file params)
                                          (throw (ex-info "rollback" {}))))))
    (t/is (empty? (th/db-query :job {:queue "postgres/cron" :name "purge-file"})))))

(t/deftest one-pass-admits-all-children-without-using-a-cursor
  (let [profile  (th/create-profile* 1)
        params   (get-params profile)
        children (th/db-exec! ["INSERT INTO file (project_id, name)
                                SELECT ?, 'Child' FROM generate_series(1, 40) RETURNING id"
                               (:project-id params)])]
    (t/is (= {:admitted 40} (schedule :project :file params)))
    (t/is (= {:admitted 0} (schedule :project :file params)))
    (t/is (= (into #{} (map :id) children)
             (into #{} (map (comp :file-id get-child-params)) (th/db-query :job {:name "purge-file"}))))
    (t/is (empty? (th/db-exec! ["SELECT * FROM reason_purge_scan_cursor"])))))

(t/deftest team-discovery-preserves-reason-and-team-path
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        params  {:team-id team-id :reason {:version 1 :root {:type :team :id team-id}}}]
    (t/is (= {:admitted 1} (schedule :team :project params)))
    (t/is (= (assoc params :project-id (:default-project-id profile))
             (get-child-params (th/db-get :job {:name "purge-project"}))))))

(t/deftest profile-discovery-admits-all-exclusive-teams-and-skips-shared-ones
  (let [owner    (th/create-profile* 1)
        member   (th/create-profile* 2)
        owner-id (:id owner)
        params   {:profile-id owner-id :reason {:version 1 :root {:type :profile :id owner-id}}}
        teams    (mapv #(:id (th/create-team* % {:profile-id owner-id})) (range 20))
        shared   (conj (set (take-nth 2 teams)) (:default-team-id owner))]
    (doseq [id shared]
      (th/db-insert! :team-profile-rel {:team-id id :profile-id (:id member)}))
    (t/is (= {:admitted 10} (schedule :profile :team params)))
    (t/is (= {:admitted 0} (schedule :profile :team params)))
    (t/is (= (into #{} (map #(hash-map :reason (:reason params) :team-id %)) (remove shared teams))
             (into #{} (map get-child-params) (th/db-query :job {:name "purge-team"}))))))

(t/deftest team-font-discovery-preserves-reason
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        font-id (uuid/next)
        params  {:team-id team-id :reason {:version 1 :root {:type :team :id team-id}}}]
    (th/db-insert! :team-font-variant {:id font-id :team-id team-id :font-id (uuid/next)
                                       :font-family "Fixture" :font-weight 400 :font-style "normal"})
    (t/is (= {:admitted 1} (schedule :team :team-font-variant params)))
    (t/is (= (assoc params :font-variant-id font-id)
             (get-child-params (th/db-get :job {:name "purge-team-font-variant"}))))))
