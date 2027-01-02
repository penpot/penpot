;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-discovery-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.purge :as purge]
   [app.jobs :as jobs]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- create-due-projects
  [n]
  (let [profile (th/create-profile* 1)]
    (into #{} (map :id)
          (th/db-exec! ["INSERT INTO project (team_id, name, deleted_at)
                          SELECT ?, 'Expired project', ? FROM generate_series(1, ?)
                          RETURNING id"
                        (:default-team-id profile) (ct/in-past "1h") n]))))

(defn- get-project-jobs
  []
  (th/db-query :job {:name "purge-project" :queue "maintenance"}))

(t/deftest one-pass-admits-all-projects-despite-an-existing-backlog
  (let [ids (create-due-projects 40)]
    (dotimes [_ 33]
      (let [id (uuid/next)]
        (purge/submit-job th/*system* :team id
                          {:team-id id :deletion-source {:type :team :id id}})))
    (t/is (= {:admitted 40} (th/run-task! :purge-project-scheduler)))
    (t/is (= (into #{} (map #(str "project:" %)) ids)
             (into #{} (map :label) (get-project-jobs))))
    (t/is (= {:admitted 0} (th/run-task! :purge-project-scheduler)))))

(t/deftest overlapping-project-schedulers-commit-only-one-job-per-object
  (create-due-projects 5)
  (let [first-insert (promise)
        second-pass  (promise)
        release      (promise)
        submit       purge/submit-job]
    (with-redefs [purge/submit-job (fn [cfg object id params]
                                     (if (= ::first-pass (::pass cfg))
                                       (let [job-id (submit cfg object id params)]
                                         (deliver first-insert true)
                                         (deref release 5000 false)
                                         job-id)
                                       (do
                                         (deliver second-pass true)
                                         (submit cfg object id params))))]
      (let [system th/*system*
            first  (future (purge/schedule-expired-objects (assoc system ::pass ::first-pass) nil :project))]
        (try
          (t/is (= true (deref first-insert 5000 :timeout)))
          (let [second (future (th/run-task! :purge-project-scheduler))]
            (t/is (= true (deref second-pass 5000 :timeout)))
            (t/is (nil? (jobs/claim system {:queue :maintenance :tenant (cf/get :tenant)})))
            (deliver release true)
            (t/is (= {:admitted 5} (deref first 5000 :timeout)))
            (t/is (= {:admitted 0} (deref second 5000 :timeout)))
            (t/is (= 5 (count (get-project-jobs)))))
          (finally (deliver release true)))))))

(t/deftest scheduler-rolls-back-the-entire-pass-if-it-loses-the-attempt
  (create-due-projects 5)
  (let [id       (jobs/submit th/*system* {::jobs/name :purge-project-scheduler
                                           ::jobs/queue :maintenance
                                           ::jobs/params {}})
        submit   purge/submit-job
        inserted (atom 0)]
    (with-redefs [purge/submit-job (fn [cfg object target params]
                                     (let [job-id (submit cfg object target params)]
                                       (when (= 2 (swap! inserted inc))
                                         (th/db-update! :job {:lease-until (ct/in-past "1s")} {:id id}))
                                       job-id))]
      (t/is (thrown? InterruptedException (th/execute-job th/*system* {:id id}))))
    (t/is (<= 2 @inserted))
    (t/is (empty? (get-project-jobs)))
    (t/is (= {:admitted 5} (th/run-task! :purge-project-scheduler)))))
