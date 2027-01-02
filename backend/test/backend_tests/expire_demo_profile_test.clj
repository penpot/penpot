;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.expire-demo-profile-test
  (:require
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [backend-tests.helpers :as th]
   [backend-tests.job-attempt-fixture :as attempt]
   [clojure.test :as t])
  (:import
   java.sql.SQLException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-profile-deadline
  [profile-id]
  (:deleted-at (th/db-get :profile {:id profile-id} {::db/remove-deleted false})))

(defn- get-delete-jobs
  []
  (th/db-query :job {:name "delete-object"}))

(defn- submit-expire-demo-profile
  [params]
  (jobs/submit th/*system* {::jobs/name :expire-demo-profile ::jobs/params params}))

(defn- make-expiration-ready
  [job-id]
  (th/db-update! :job {:scheduled-at (ct/in-past "1m")} {:id job-id}))

(defn- create-demo-with-ready-expiration
  []
  (let [out   (binding [cf/flags (conj cf/flags :demo-users)]
                (th/command! {::th/type :create-demo-profile}))
        [job] (th/db-query :job {:name "expire-demo-profile"})
        demo  (th/db-get :profile {:email (get-in out [:result :email])})]
    (t/is (th/success? out))
    (make-expiration-ready (:id job))
    {:job job :profile-id (:id demo)}))

(t/deftest demo-expiration-retries-after-a-transient-marking-failure
  (let [{:keys [job profile-id]} (create-demo-with-ready-expiration)
        job-id                 (:id job)
        update-profile         db/update!
        retry                  (with-redefs [db/update!
                                             (fn [cfg table changes where & opts]
                                               (let [result (apply update-profile cfg table changes where opts)]
                                                 (when (and (= :profile table) (= {:id profile-id} where))
                                                   (throw (SQLException. "demo mark deadlock" "40P01")))
                                                 result))]
                                 (th/execute-job th/*system* job))]
    (t/is (= "retry" (:status retry)))
    (t/is (= 1 (:retry-num retry)))
    (t/is (nil? (get-profile-deadline profile-id)))
    (make-expiration-ready job-id)
    (t/is (= "completed" (:status (th/execute-job th/*system* job))))
    (t/is (some? (get-profile-deadline profile-id)))))

(t/deftest demo-expiration-replays-after-losing-its-lease-before-marking
  (let [{:keys [job profile-id]} (create-demo-with-ready-expiration)
        {job-id :id :keys [tenant]} job]
    (t/is (= job-id (:id (th/claim-job th/*system* job-id))))
    (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id job-id})
    (jobs/reconcile-expired th/*system* tenant)
    (t/is (= {:id job-id :status "retry" :retry-num 0}
             (select-keys (jobs/get-job th/*system* job-id) [:id :status :retry-num])))
    (t/is (nil? (get-profile-deadline profile-id)))
    (make-expiration-ready job-id)
    (t/is (= "completed" (:status (th/execute-job th/*system* job))))
    (t/is (some? (get-profile-deadline profile-id)))))

(t/deftest demo-expiration-replays-after-the-profile-mark-commits-without-a-job-outcome
  (let [{:keys [job profile-id]} (create-demo-with-ready-expiration)
        {job-id :id :keys [tenant]} job]
    (t/is (= job-id (:id (th/claim-job th/*system* job-id))))
    (th/run-claimed-handler th/*system* job-id {:profile-id profile-id})
    (let [marked-at (get-profile-deadline profile-id)]
      (t/is (some? marked-at))
      (th/db-update! :job {:lease-until (ct/in-past "1m")} {:id job-id})
      (jobs/reconcile-expired th/*system* tenant)
      (t/is (= {:id job-id :status "retry" :retry-num 0}
               (select-keys (jobs/get-job th/*system* job-id) [:id :status :retry-num])))
      (make-expiration-ready job-id)
      (let [completed (th/execute-job th/*system* job)]
        (t/is (= "completed" (:status completed)))
        (t/is (= 2 (:attempt-no completed)))
        (t/is (= marked-at (get-profile-deadline profile-id)))))))

(t/deftest revoked-expire-demo-profile-rolls-back-profile-mark
  (let [profile-id (:id (th/create-profile* 1 {:is-demo true}))
        params     {:profile-id profile-id}
        job-id     (submit-expire-demo-profile params)
        update     db/update!
        _          (assert (= job-id (:id (th/claim-job th/*system* job-id))))
        cause      (attempt/run-with-revocation
                    job-id
                    (fn [pause]
                      (with-redefs [db/update! (fn [cfg table changes where & options]
                                                 (let [result (apply update cfg table changes where options)]
                                                   (when (and (= table :profile) (= where {:id profile-id}))
                                                     (pause))
                                                   result))]
                        (th/run-claimed-handler th/*system* job-id params))))]
    (t/is (instance? InterruptedException cause))
    (t/is (nil? (get-profile-deadline profile-id)))
    (t/is (empty? (get-delete-jobs)))
    (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))))

(t/deftest active-expire-demo-profile-commits-only-the-profile-mark
  (let [profile-id (:id (th/create-profile* 1 {:is-demo true}))
        job-id     (submit-expire-demo-profile {:profile-id profile-id})
        now        (ct/inst "2025-10-31T00:00:00Z")
        job        (binding [ct/*clock* (ct/fixed-clock now)]
                     (th/execute-job th/*system* {:id job-id}))]
    (t/is (= "completed" (:status job)))
    (t/is (= now (get-profile-deadline profile-id)))
    (t/is (empty? (get-delete-jobs)))))

(t/deftest direct-expire-demo-profile-preserves-an-existing-deadline
  (let [profile-id (:id (th/create-profile* 1 {:is-demo true}))
        now        (ct/inst "2025-10-31T00:00:00Z")
        deadline   (ct/minus now (ct/duration "1h"))]
    (th/db-update! :profile {:deleted-at deadline} {:id profile-id})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (th/run-task! :expire-demo-profile {:profile-id profile-id}))
    (t/is (= deadline (get-profile-deadline profile-id)))
    (t/is (empty? (get-delete-jobs)))))
