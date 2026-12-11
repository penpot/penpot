;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.profile-purge-scheduler-reason-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.features.deletion-order :as orders]
   [app.jobs :as jobs]
   [app.tasks.purge-continuation :as continuation]
   [app.tasks.purge-queue :as queue]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- flags []
  (conj cf/flags :file-purge-jobs :project-purge-jobs :team-purge-jobs
        :profile-purge-jobs :deletion-generations :preserve-deleted-libraries))

(defn- mark [id]
  (db/tx-run! th/*system*
              (fn [cfg]
                (db/update! cfg :profile {:deleted-at (ct/in-past "1h")} {:id id})
                (model/record cfg :profile id))))

(defn- get-profile [id]
  (th/db-get :profile {:id id} {::db/remove-deleted false}))

(defn- detach-defaults [id]
  (th/db-update! :profile {:default-team-id nil :default-project-id nil} {:id id})
  (db/delete! th/*system* :team-profile-rel {:profile-id id}))

(defn- get-new-job [name]
  (first (th/db-query :job {:name name :status "new"})))

(defn- execute [name]
  (#'runner/execute-job th/*system* (get-new-job name)))

(t/deftest scheduler-finalizes-empty-profile-and-detaches-active-job
  (let [id (:id (th/create-profile* 1))
        active (th/create-job* :export-binfile {:profile-id id})]
    (detach-defaults id)
    (mark id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (let [job (get-new-job "purge-profile")]
        (t/is (= {:profile-id (str id) :reason {:version 1 :root {:type "profile" :id (str id)}}}
                 (:params (jobs/get-job th/*system* (:id job)))))
        (t/is (nil? (orders/get-deletion-order th/*system* :profile id)))
        (t/is (= {:deleted true} (:result (execute "purge-profile"))))
        (t/is (nil? (get-profile id)))
        (t/is (nil? (:profile-id (jobs/get-job th/*system* active))))))))

(t/deftest scheduler-delegates-owned-team-and-resumes-parent
  (let [{:keys [id default-team-id]} (th/create-profile* 1)]
    (mark id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      ;; Finish the scheduler's full-page turn before probing parent continuations.
      (t/is (= {:admitted 0} (th/run-task! :profile-purge-scheduler {})))
      (t/is (= {:deleted false :waiting true} (:result (execute "purge-profile"))))
      (t/is (= 1 (count (th/db-query :purge-continuation {:object-id id}))))
      (t/is (= {:deleted false :waiting true} (:result (execute "purge-team"))))
      (t/is (= {:deleted true} (:result (execute "purge-project"))))
      (th/db-exec! ["UPDATE purge_continuation SET next_attempt_at = clock_timestamp() - interval '1 second'"])
      (t/is (pos? (:admitted (continuation/run-pass th/*system*))))
      (t/is (= {:deleted true} (:result (execute "purge-team"))))
      (th/db-exec! ["UPDATE purge_continuation SET next_attempt_at = clock_timestamp() - interval '1 second'"])
      (continuation/run-pass th/*system*)
      (t/is (= {:deleted true} (:result (execute "purge-profile"))))
      (t/is (nil? (get-profile id)))
      (t/is (nil? (th/db-get :team {:id default-team-id})))
      (t/is (empty? (th/db-query :purge-continuation {:object-id id})))
      (t/is (nil? (orders/get-deletion-order th/*system* :profile id))))))

(t/deftest shared-owned-team-remains-after-scheduler
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:profile-id other :team-id default-team-id})
    (mark id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (t/is (= {:deleted false :blocked "owned-team-has-participants"} (:result (execute "purge-profile"))))
      (t/is (some? (get-profile id)))
      (t/is (some? (th/db-get :team {:id default-team-id})))
      (t/is (empty? (th/db-query :job {:name "purge-team"}))))))

(t/deftest scheduler-job-revalidates-restored-profile
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (th/db-update! :profile {:deleted-at nil} {:id id})
      (model/forget th/*system* :profile id)
      (t/is (= {:deleted false} (:result (execute "purge-profile"))))
      (t/is (some? (get-profile id))))))

(t/deftest scheduler-job-revalidates-current-deadline
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id id})
      (t/is (= {:deleted false} (:result (execute "purge-profile"))))
      (t/is (some? (get-profile id))))))

(t/deftest scheduler-job-revalidates-marker
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (model/forget th/*system* :profile id)
      (t/is (= {:deleted false} (:result (execute "purge-profile"))))
      (t/is (some? (get-profile id))))))

(t/deftest scheduler-admits-without-legacy-profile-flag
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (disj (flags) :profile-purge-jobs)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-profile"})))))))

(t/deftest full-queue-retries-without-losing-profile
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (flags)]
      (dotimes [_ 32]
        (jobs/submit th/*system* {::jobs/name :purge-file ::jobs/queue :purge
                                  ::jobs/params {:file-id (uuid/next) :generation (uuid/next)}}))
      (t/is (= {:admitted 0} (th/run-task! :profile-purge-scheduler {})))
      (t/is (some? (get-profile id)))
      (th/db-exec! ["UPDATE job SET status = 'completed' WHERE queue = 'purge'"])
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {}))))))

(t/deftest active-profile-purge-job-defers-admission
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (flags)]
      (jobs/submit th/*system* {::jobs/name :purge-profile ::jobs/queue :purge
                                ::jobs/params {:profile-id id :generation (uuid/next)}})
      (t/is (= {:admitted 0} (th/run-task! :profile-purge-scheduler {})))
      (t/is (= 1 (count (th/db-query :job {:name "purge-profile"})))))))

(t/deftest legacy-orders-roots-and-collector-candidates-all-progress
  (let [root (:id (th/create-profile* 1))
        legacy (:id (th/create-profile* 2))
        unordered (:id (th/create-profile* 3))
        generation (uuid/next)]
    (mark root)
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id unordered})
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/update! cfg :profile {:deleted-at (ct/in-past "1h")} {:id legacy})
                  (orders/record-order cfg :profile legacy {:generation generation :root-type :profile :root-id legacy})))
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 3} (th/run-task! :profile-purge-scheduler {})))
      (t/is (= 3 (count (th/db-query :job {:name "purge-profile" :status "new"}))))
      (let [params (set (map #(->> (:id %) (jobs/get-job th/*system*) :params)
                             (th/db-query :job {:name "purge-profile" :status "new"})))]
        (t/is (= #{{:profile-id (str unordered) :legacy true}
                   {:profile-id (str legacy) :generation (str generation)}
                   {:profile-id (str root) :reason {:version 1 :root {:type "profile" :id (str root)}}}}
                 params)))
      (t/is (nil? (orders/get-deletion-order th/*system* :profile root)))
      (t/is (nil? (orders/get-deletion-order th/*system* :profile unordered))))))

(t/deftest unordered-profile-progresses-through-verified-legacy-handoff
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)]
    (th/db-update! :profile {:deleted-at (ct/in-past "24h")} {:id id})
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (t/is (nil? (orders/get-deletion-order th/*system* :profile id)))
      (t/is (= {:deleted true} (:result (execute "purge-profile"))))
      (t/is (nil? (get-profile id)))
      (t/is (nil? (orders/get-deletion-order th/*system* :profile id)))
      (let [handoff (th/db-get :profile-purge-target {:profile-id id :team-id default-team-id})
            order   (orders/get-deletion-order th/*system* :team default-team-id)]
        (t/is (= default-project-id (:default-project-id handoff)))
        (t/is (= id (:root-id order)))
        (t/is (= (:generation handoff) (:generation order)))
        (t/is (some? (:generation order)))))))

(t/deftest failed-root-waits-before-retry
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (th/db-exec! ["UPDATE job SET status = 'failed' WHERE name = 'purge-profile'"])
      (t/is (= {:admitted 0} (th/run-task! :profile-purge-scheduler {})))
      (th/db-exec! ["UPDATE job SET created_at = ? WHERE name = 'purge-profile'" (ct/in-past "2m")])
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {}))))))

(t/deftest failed-admission-rolls-back-discovery-state
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (flags)
                  queue/submit-hierarchy (fn [& _] (throw (ex-info "admission failed" {})))]
      (t/is (thrown? clojure.lang.ExceptionInfo (th/run-task! :profile-purge-scheduler {})))
      (t/is (empty? (th/db-exec! ["SELECT object_type FROM purge_discovery_cursor WHERE object_type LIKE 'profile%'"])))
      (t/is (empty? (th/db-query :job {:name "purge-profile"}))))))

(t/deftest fresh-and-retry-roots-both-progress
  (let [id (:id (th/create-profile* 1))]
    (mark id)
    (with-redefs [cf/flags (flags)]
      (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
      (th/db-exec! ["UPDATE job SET status = 'failed', created_at = ? WHERE name = 'purge-profile'"
                    (ct/in-past "2m")])
      (mark (:id (th/create-profile* 2)))
      (t/is (= {:admitted 2} (th/run-task! :profile-purge-scheduler {})))
      (t/is (= 2 (count (th/db-query :job {:name "purge-profile" :status "new"})))))))
