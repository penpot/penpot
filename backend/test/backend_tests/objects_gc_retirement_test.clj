;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.objects-gc-retirement-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.jobs :as jobs]
   [app.main :as main]
   [app.worker :as wrk]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [clojure.walk :as walk]
   [integrant.core :as ig]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private tenant "retirement-test")

(defn- insert-job
  [attrs]
  (th/db-insert! :job (merge {:id (uuid/next)
                              :name "objects-gc"
                              :tenant tenant
                              :queue "cron"
                              :status "new"}
                             attrs)))

(t/deftest worker-startup-runs-migrations-before-consumers
  (let [workers   #{::wrk/cron ::wrk/reconciler ::wrk/runners}
        keys      (conj workers :app.migrations/migrations)
        config    (->> (select-keys (merge main/system-config main/worker-config) keys)
                       (walk/postwalk
                        #(if (and (ig/ref? %) (not (keys (:key %))))
                           (get th/*system* (:key %))
                           %)))
        init      ig/init-key
        started   (atom [])
        system    (with-redefs [ig/init-key
                                (fn [key params]
                                  (swap! started conj key)
                                  (init key params))]
                    (ig/init config))]
    (try
      (t/is (= :app.migrations/migrations (first @started)))
      (t/is (= workers (set (rest @started))))
      (t/is (not (contains? (::jobs/defs th/*system*) :objects-gc)))
      (t/is (nil? (th/db-get :scheduled-task {:id "objects-gc"})))
      (t/is (every? #(th/db-get :scheduled-task {:id %})
                    ["purge-file-snapshots" "purge-file-assets"
                     "upload-sessions-gc" "purge-team-font-scheduler"]))
      (finally
        (ig/halt! system)))))

(t/deftest unclaimed-legacy-jobs-do-not-prevent-history-and-file-purge
  (let [cfg       th/*system*
        profile   (th/create-profile* 1)
        opts      {:profile-id (:id profile) :project-id (:default-project-id profile)}
        file-id   (:id (th/create-file* 1 opts))
        other-id  (:id (th/create-file* 2 opts))
        snap-id   (uuid/next)
        deadline  (ct/truncate (ct/in-past "1h") :micros)]
    (th/insert-history {:id snap-id :file-id file-id :kind fchanges/snapshot-kind :revn 1
                        :label "Legacy" :deleted-at deadline}
                       {:type "snapshot" :deleted-at nil})
    (th/db-update! :file {:deleted-at deadline} {:id other-id})
    (let [scan     (insert-job {})
          snapshot (insert-job {:name "delete-object"
                                :params (db/json {:object :snapshot :id snap-id :file-id file-id :deleted-at deadline})})
          cascade  (insert-job {:name "delete-object"
                                :params (db/json {:object :file :id other-id :deleted-at deadline})})]
      (t/is (nil? (jobs/claim cfg {:tenant tenant :queue :maintenance})))
      (doseq [job [scan snapshot cascade]]
        (t/is (= "new" (:status (jobs/get-job cfg (:id job)))))
        (t/is (empty? (th/db-query :job-event {:job-id (:id job)}))))
      (t/is (nil? (:deleted-at (th/db-get :file-data {:file-id file-id :id snap-id} {::db/remove-deleted false}))))
      (t/is (= {:processed 1} (th/run-task! :purge-file-snapshots {})))
      (t/is (nil? (th/db-get :file-data {:file-id file-id :id snap-id} {::db/remove-deleted false})))
      (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-file" :status "new"}))]
        (t/is (= {:deleted true} (:result (th/execute-job th/*system* job)))))
      (t/is (nil? (th/db-get :file {:id other-id} {::db/remove-deleted false}))))))
