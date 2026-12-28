;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.demo-purge-test
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.jobs :as jobs]
   [backend-tests.helpers :as th]
   [backend-tests.job-attempt-fixture :as attempt]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-profile-deadline
  [profile-id]
  (:deleted-at (th/db-get :profile {:id profile-id} {::db/remove-deleted false})))

(defn- get-delete-jobs
  []
  (th/db-query :job {:name "delete-object"}))

(defn- submit-demo-purge
  [params]
  (jobs/submit th/*system* {::jobs/name :demo-purge ::jobs/params params}))

(t/deftest revoked-demo-purge-rolls-back-profile-mark
  (let [profile-id (:id (th/create-profile* 1 {:is-demo true}))
        params     {:profile-id profile-id}
        job-id     (submit-demo-purge params)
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
    (t/is (= :job-interrupted (:code (ex-data cause))))
    (t/is (nil? (get-profile-deadline profile-id)))
    (t/is (empty? (get-delete-jobs)))
    (t/is (= "cancelled" (:status (jobs/get-job th/*system* job-id))))))

(t/deftest active-demo-purge-commits-only-the-profile-mark
  (let [profile-id (:id (th/create-profile* 1 {:is-demo true}))
        job-id     (submit-demo-purge {:profile-id profile-id})
        now        (ct/inst "2025-10-31T00:00:00Z")
        job        (binding [ct/*clock* (ct/fixed-clock now)]
                     (th/execute-job th/*system* {:id job-id}))]
    (t/is (= "completed" (:status job)))
    (t/is (= now (get-profile-deadline profile-id)))
    (t/is (empty? (get-delete-jobs)))))

(t/deftest direct-demo-purge-preserves-an-existing-deadline
  (let [profile-id (:id (th/create-profile* 1 {:is-demo true}))
        now        (ct/inst "2025-10-31T00:00:00Z")
        deadline   (ct/minus now (ct/duration "1h"))]
    (th/db-update! :profile {:deleted-at deadline} {:id profile-id})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (th/run-task! :demo-purge {:profile-id profile-id}))
    (t/is (= deadline (get-profile-deadline profile-id)))
    (t/is (empty? (get-delete-jobs)))))
