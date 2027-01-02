;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.legacy-hierarchy-purge-test
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- execute-next [name]
  (when-let [job (first (th/db-query :job {:name name :status "new"}))]
    (th/execute-job th/*system* job)))

(defn- mark-due [table id]
  (th/db-update! table {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- present? [table id]
  (some? (th/db-get table {:id id} {::db/remove-deleted false})))

(defn- finish [job]
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)])
  (:result (th/execute-job th/*system* job)))

(t/deftest due-project-purges-an-unmarked-file
  (let [profile    (th/create-profile* 1)
        team-id    (:id (th/create-team* 1 {:profile-id (:id profile)}))
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id team-id}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))]
    (mark-due :project project-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-project-scheduler {})))
    (let [parent (execute-next "purge-project")]
      (t/is (= "retry" (:status parent)))
      (t/is (present? :file file-id))
      (t/is (present? :project project-id))
      (t/is (= {:deleted true} (:result (execute-next "purge-file"))))
      (t/is (not (present? :file file-id)))
      (t/is (= {:deleted true} (finish parent))))
    (t/is (not (present? :project project-id)))))

(t/deftest due-team-schedules-live-projects
  (let [profile    (th/create-profile* 1)
        team-id    (:id (th/create-team* 1 {:profile-id (:id profile)}))
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id team-id}))]
    (mark-due :team team-id)
    (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler {})))
    (let [parent (execute-next "purge-team")]
      (t/is (= "retry" (:status parent)))
      (t/is (seq (th/db-query :job {:name "purge-project" :status "new"})))
      (t/is (present? :project project-id))
      (let [n (count (th/db-query :project {:team-id team-id} {::db/remove-deleted false}))]
        (dotimes [_ n]
          (t/is (= {:deleted true} (:result (execute-next "purge-project"))))))
      (t/is (not (present? :project project-id)))
      (t/is (= {:deleted true} (finish parent))))
    (t/is (not (present? :team team-id)))))

(t/deftest due-profile-keeps-its-team-until-child-work-completes
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)]
    (mark-due :profile id)
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
    (t/is (= "retry" (:status (execute-next "purge-profile"))))
    (t/is (present? :profile id))
    (t/is (present? :team default-team-id))
    (t/is (present? :project default-project-id))
    (t/is (= 1 (count (th/db-query :job {:name "purge-team" :status "new"}))))))

(t/deftest due-profile-keeps-a-co-owned-team
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:team-id default-team-id :profile-id other :is-owner true})
    (mark-due :profile id)
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
    (let [{:keys [status result]} (execute-next "purge-profile")]
      (t/is (= "completed" status))
      (t/is (false? (:deleted result)))
      (t/is (string? (:blocked result))))
    (t/is (present? :profile id))
    (t/is (present? :team default-team-id))
    (t/is (empty? (th/db-query :job {:name "purge-team" :status "new"})))))
