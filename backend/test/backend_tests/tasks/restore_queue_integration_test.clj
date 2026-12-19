;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.tasks.restore-queue-integration-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.rpc :as-alias rpc]
   [app.worker :as wrk]
   [app.worker.runner :as wrkr]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each (th/serial th/database-reset th/clean-storage))

(defn- run-one
  [queue defs]
  (let [cfg (assoc th/*system* ::jobs/defs defs)]
    (when-let [job (jobs/claim-next cfg {:tenant (cf/get :tenant) :queue queue})]
      (#'wrkr/run-job cfg job))))

(t/deftest restore-runner-is-wired-to-a-dedicated-queue
  (let [restore (get main/worker-config [:app.main/restore ::wrk/runner])
        purge   (get main/worker-config [:app.main/purge ::wrk/runner])]
    (t/is (= :restore (::wrk/queue restore)))
    (t/is (pos? (::wrk/parallelism restore)))
    (t/is (= :purge (::wrk/queue purge)))
    (t/is (pos? (::wrk/parallelism purge)))))

(t/deftest restore-bypasses-old-default-runner-and-purge-backlog
  (let [profile  (th/create-profile* 1)
        file-id  (:id (th/create-file* 1 {:profile-id (:id profile)
                                          :project-id (:default-project-id profile)}))
        defs     (jobs/get-defs th/*system*)
        old-defs (dissoc defs :restore-deleted-team-files
                         :propagate-restore-file-deletions)]
    (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id file-id})
    (let [out    (th/command! {::th/type :restore-deleted-team-files
                               ::rpc/profile-id (:id profile)
                               :team-id (:default-team-id profile)
                               :ids #{file-id}})
          job    (first (th/db-query :job {:name "restore-deleted-team-files"}))
          job-id (:id job)]
      (t/is (th/success? out))
      (t/is (some? job-id))
      (t/is (= "postgres/restore" (:queue job)))
      (t/is (true? (:replay-safe job)))
      (dotimes [_ 40]
        (jobs/submit th/*system* {::jobs/name :purge-file
                                  ::jobs/queue :purge
                                  ::jobs/delay (ct/duration "1h")
                                  ::jobs/params {:file-id (uuid/next) :legacy true}}))
      (let [purge-jobs (th/db-query :job {:queue "postgres/purge" :status "new"})]
        (t/is (= 40 (count purge-jobs)))
        (run-one :default old-defs)
        (t/is (= "new" (:status (jobs/get-job th/*system* job-id))))
        (run-one :restore defs)
        (let [result (jobs/get-job th/*system* job-id)]
          (t/is (= "completed" (:status result)))
          (t/is (= #{file-id} (:result result))))
        (t/is (nil? (:deleted-at (th/db-get :file {:id file-id}
                                            {::db/remove-deleted false}))))
        (t/is (= [:end #{file-id}] (last (th/consume-sse (:result out)))))
        (t/is (= (set (map :id purge-jobs))
                 (into #{} (map :id) (th/db-query :job {:queue "postgres/purge" :status "new"}))))))))
