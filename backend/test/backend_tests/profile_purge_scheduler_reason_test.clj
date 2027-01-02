;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.profile-purge-scheduler-reason-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- mark [id]
  (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- get-profile [id]
  (th/db-get :profile {:id id} {::db/remove-deleted false}))

(defn- detach-defaults [id]
  (th/db-update! :profile {:default-team-id nil :default-project-id nil} {:id id})
  (db/delete! th/*system* :team-profile-rel {:profile-id id}))

(defn- get-new-job [name]
  (th/db-get :job {:name name :status "new"}))

(defn- execute [job]
  (th/execute-job th/*system* job))

(defn- schedule []
  (th/run-task! :purge-profile-scheduler))

(defn- root-params [id]
  {:profile-id (str id) :deletion-source {:type "profile" :id (str id)}})

(defn- make-ready [job]
  (th/db-update! :job {:scheduled-at (ct/in-past "1s")} {:id (:id job)}))

(defn- check-waiting [job row]
  (t/is (= (:id job) (:id row)))
  (t/is (= "retry" (:status row)))
  (t/is (nil? (:result row)))
  (t/is (zero? (:retry-num row)))
  (t/is (ct/is-after? (:scheduled-at row) (:modified-at row))))

(t/deftest scheduler-finalizes-empty-profile-and-detaches-active-job
  (let [id     (:id (th/create-profile* 1))
        active (th/create-job* :export-binfile {:profile-id id})]
    (detach-defaults id)
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-new-job "purge-profile")]
      (t/is (= (root-params id) (:params (jobs/get-job th/*system* (:id job)))))
      (t/is (= {:deleted true} (:result (execute job))))
      (t/is (nil? (get-profile id)))
      (t/is (nil? (:profile-id (jobs/get-job th/*system* active)))))))

(t/deftest scheduler-delegates-owned-team-and-resumes-the-same-parent
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (let [profile-job (get-new-job "purge-profile")]
      (check-waiting profile-job (execute profile-job))
      (t/is (= {:admitted 0} (schedule)))
      (let [team-job (get-new-job "purge-team")]
        (check-waiting team-job (execute team-job))
        (t/is (= {:deleted true} (:result (execute (get-new-job "purge-project")))))
        (make-ready team-job)
        (t/is (= {:deleted true} (:result (execute team-job)))))
      (make-ready profile-job)
      (t/is (= {:deleted true} (:result (execute profile-job))))
      (t/is (nil? (get-profile id)))
      (t/is (nil? (th/db-get :team {:id default-team-id} {::db/remove-deleted false})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-profile"}))))
      (t/is (= 1 (count (th/db-query :job {:name "purge-team"})))))))

(t/deftest profile-waits-for-shared-team-after-scheduler
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:profile-id other :team-id default-team-id})
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-new-job "purge-profile")]
      (check-waiting job (execute job)))
    (t/is (some? (get-profile id)))
    (t/is (some? (th/db-get :team {:id default-team-id})))
    (t/is (some? (get-new-job "purge-team")))))

(t/deftest scheduler-does-not-purge-unverified-profile-defaults
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (db/delete! th/*system* :team-profile-rel {:profile-id id})
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (let [row (execute (get-new-job "purge-profile"))]
      (t/is (= "completed" (:status row)))
      (t/is (= {:deleted false :blocked "unverified-defaults"} (:result row))))
    (t/is (= default-team-id (:default-team-id (get-profile id))))
    (t/is (some? (th/db-get :team {:id default-team-id})))
    (t/is (empty? (th/db-query :job {:name "purge-team"})))))

(t/deftest scheduler-job-revalidates-restored-profile
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (th/db-update! :profile {:deleted-at nil} {:id id})
    (t/is (= {:deleted false} (:result (execute (get-new-job "purge-profile")))))
    (t/is (some? (get-profile id)))))

(t/deftest scheduler-job-revalidates-current-deadline
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id id})
    (t/is (= {:deleted false} (:result (execute (get-new-job "purge-profile")))))
    (t/is (= {:admitted 0} (schedule)))
    (t/is (some? (get-profile id)))
    (t/is (nil? (get-new-job "purge-team")))
    (th/db-exec! ["UPDATE profile SET deleted_at = clock_timestamp() - interval '1 second' WHERE id = ?" id])
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-new-job "purge-profile")]
      (check-waiting job (execute job))
      (t/is (some? (get-new-job "purge-team"))))))

(t/deftest queued-child-rechecks-profile-deadline
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-new-job "purge-profile")]
      (check-waiting job (execute job)))
    (th/db-update! :profile {:deleted-at (ct/in-future "24h")} {:id id})
    (t/is (= {:deleted false} (:result (execute (get-new-job "purge-team")))))
    (t/is (some? (th/db-get :team {:id default-team-id})))
    (t/is (nil? (get-new-job "purge-project")))))

(t/deftest active-profile-job-keeps-its-label-while-waiting-for-children
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-new-job "purge-profile")]
      (t/is (= {:admitted 0} (schedule)))
      (check-waiting job (execute job))
      (t/is (= {:admitted 0} (schedule)))
      (t/is (= [(:id job)] (mapv :id (th/db-query :job {:name "purge-profile"}))))
      (t/is (some? (get-profile id))))))

(t/deftest scheduler-admits-all-and-only-due-profile-marks
  (let [ids       (mapv #(:id (th/create-profile* %)) [1 2 3 4 5])
        due       (subvec ids 0 3)
        future-id (ids 3)]
    (doseq [id due]
      (mark id))
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id future-id})
    (t/is (= {:admitted 3} (schedule)))
    (let [jobs (th/db-query :job {:name "purge-profile" :status "new"})]
      (t/is (= (into #{} (map root-params) due)
               (into #{} (map #(:params (jobs/get-job th/*system* (:id %)))) jobs))))))

(t/deftest marked-profile-keeps-ownership-until-children-are-purged
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (th/db-update! :profile {:deleted-at (ct/in-past "24h")} {:id id})
    (t/is (= {:admitted 1} (schedule)))
    (let [job (get-new-job "purge-profile")]
      (check-waiting job (execute job))
      (t/is (some? (get-profile id)))
      (t/is (some? (th/db-get :team {:id default-team-id})))
      (t/is (some? (th/db-get :team-profile-rel {:profile-id id :team-id default-team-id})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-team" :status "new"})))))))

(t/deftest submission-failure-rolls-back-the-profile-scheduler-pass
  (mark (:id (th/create-profile* 1)))
  (mark (:id (th/create-profile* 2)))
  (let [inserted (atom [])
        submit   purge/submit-job]
    (with-redefs [purge/submit-job (fn [cfg object id params]
                                     (let [job-id (submit cfg object id params)]
                                       (when (= 2 (count (swap! inserted conj job-id)))
                                         (throw (ex-info "Rollback after inserting both jobs" {})))
                                       job-id))]
      (t/is (thrown-with-msg? clojure.lang.ExceptionInfo #"Rollback after inserting"
                              (schedule))))
    (t/is (= 2 (count @inserted)))
    (t/is (every? uuid? @inserted))
    (t/is (empty? (th/db-query :job {:name "purge-profile"})))
    (t/is (= {:admitted 2} (schedule)))))

(t/deftest fresh-profile-and-failed-profile-both-progress-on-the-next-tick
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (t/is (= {:admitted 1} (schedule)))
    (let [job     (get-new-job "purge-profile")
          job-id  (:id job)
          attempt (th/claim-job th/*system* job-id)]
      (t/is (= 1 (jobs/fail (assoc th/*system* ::jobs/attempt-token (:attempt-token attempt))
                            job-id {:type :internal :code :test-failure :hint "Fixture failure"})))
      (mark (:id (th/create-profile* 2)))
      (t/is (= {:admitted 2} (schedule)))
      (t/is (= 2 (count (th/db-query :job {:name "purge-profile" :status "new"})))))))
