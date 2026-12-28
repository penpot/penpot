;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.file-gc-scheduler-test
  (:require
   [app.common.time :as ct]
   [app.config :as cf]
   [app.jobs :as jobs]
   [app.tasks.file-gc :as fgc]
   [app.tasks.file-gc-scheduler :as fgc.scheduler]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest min-age-validation
  (let [cfg th/*system*]
    (t/testing "int millis, text and absence validate"
      (t/is (uuid? (jobs/submit cfg {::jobs/name   :file-gc-scheduler
                                     ::jobs/params {:min-age 3600000}})))
      (t/is (uuid? (jobs/submit cfg {::jobs/name   :file-gc-scheduler
                                     ::jobs/params {:min-age "1h"}})))
      (t/is (uuid? (jobs/submit cfg {::jobs/name   :file-gc-scheduler
                                     ::jobs/params {}}))))
    (t/testing "garbage fails at submit instead of burning retries"
      (t/is (thrown-with-msg? Exception #"check error"
                              (jobs/submit cfg {::jobs/name   :file-gc-scheduler
                                                ::jobs/params {:min-age {:bogus true}}}))))))

(t/deftest scheduler-submits-one-job-per-eligible-file
  (let [profile (th/create-profile* 1)]
    (doseq [i [1 2 3]]
      (let [file (th/create-file* i {:profile-id (:id profile)
                                     :project-id (:default-project-id profile)})]
        ;; Make the files deterministically eligible: pending trim and
        ;; modified long enough ago.
        (th/db-update! :file {:has-media-trimmed false
                              :modified-at (ct/in-past "2h")}
                       {:id (:id file)})))
    (let [result (fgc.scheduler/execute-file-gc-scheduler th/*system* {:min-age "1h"})]
      (t/is (= 3 (:processed result)))
      (t/is (= ["postgres/cron" "postgres/cron" "postgres/cron"]
               (mapv :queue (th/db-query :job {:name "file-gc"})))))))

(t/deftest queued-scheduler-does-not-submit-file-gc-jobs-while-paused
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (th/db-update! :file {:has-media-trimmed false
                          :modified-at (ct/in-past "2h")}
                   {:id (:id file)})
    (jobs/submit th/*system* {::jobs/name :file-gc-scheduler
                              ::jobs/params {:min-age "1h"}})
    (th/run-pending-jobs)
    (t/is (empty? (th/db-query :job {:name "file-gc"})))))

(t/deftest queued-file-gc-does-not-touch-the-file-or-schedule-offload-while-paused
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})
        file-id (:id file)]
    (th/db-update! :file {:has-media-trimmed false} {:id file-id})
    (jobs/submit th/*system* {::jobs/name :file-gc
                              ::jobs/params {:file-id file-id :revn (:revn file)}})
    (binding [cf/flags (conj cf/flags :tiered-file-data-storage)]
      (th/run-pending-jobs))
    (t/is (false? (:has-media-trimmed (th/db-get :file {:id file-id}))))
    (t/is (empty? (th/db-query :job {:name "offload-file-data"})))))

(t/deftest explicit-file-gc-routes-offload-to-maintenance-when-requested
  (let [profile (th/create-profile* 1)
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:default-project-id profile)})]
    (binding [cf/flags (conj cf/flags :tiered-file-data-storage)]
      (t/is (true? (fgc/execute-file-gc th/*system* {:file-id (:id file) :revn (:revn file)}))))
    (let [[job] (th/db-query :job {:name "offload-file-data"})]
      (t/is (= "postgres/cron" (:queue job)))
      (t/is (= 10 (:priority job))))))
