;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at https://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.legacy-hierarchy-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.deletion-order :as orders]
   [app.worker.runner :as runner]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- execute-next [name]
  (when-let [job (first (th/db-query :job {:name name :status "new"}))]
    (:result (#'runner/execute-job th/*system* job))))

(defn- mark-due [table id]
  (th/db-update! table {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- present? [table id]
  (some? (th/db-get table {:id id} {::db/remove-deleted false})))

(t/deftest inherited-project-can-wait-for-independently-due-files
  (let [profile    (th/create-profile* 1)
        team-id    (:id (th/create-team* 1 {:profile-id (:id profile)}))
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id team-id}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        generation (uuid/next)]
    (mark-due :project project-id)
    (orders/record-order th/*system* :project project-id
                         {:root-type :team :root-id team-id :generation generation})
    (orders/record-propagation th/*system* :project project-id generation)
    (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
    (t/is (= {:deleted false :waiting true} (execute-next "purge-project")))
    (t/is (nil? (th/db-get :purge-continuation {:object-id project-id})))
    (t/is (= [] (th/db-query :job {:name "purge-file"})))
    (t/is (present? :file file-id))
    (t/is (present? :project project-id))
    (mark-due :file file-id)
    (t/is (= {:admitted 1} (th/run-task! :file-purge-scheduler {})))
    (t/is (= {:deleted true} (execute-next "purge-file")))
    (t/is (= {:admitted 1} (th/run-task! :project-purge-scheduler {})))
    (t/is (= {:deleted true} (execute-next "purge-project")))
    (t/is (not (present? :project project-id)))))

(t/deftest team-without-an-order-does-not-delete-a-live-project
  (let [profile    (th/create-profile* 1)
        team-id    (:id (th/create-team* 1 {:profile-id (:id profile)}))
        project-id (:id (th/create-project* 1 {:profile-id (:id profile) :team-id team-id}))]
    (mark-due :team team-id)
    (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
    (t/is (= {:deleted false :waiting true} (execute-next "purge-team")))
    (t/is (nil? (th/db-get :purge-continuation {:object-id team-id})))
    (t/is (= [] (th/db-query :job {:name "purge-project"})))
    (t/is (present? :project project-id))
    (th/db-update! :project {:deleted-at (ct/in-past "1h")} {:team-id team-id})
    (let [n (count (th/db-query :project {:team-id team-id} {::db/remove-deleted false}))]
      (t/is (= {:admitted n} (th/run-task! :project-purge-scheduler {})))
      (dotimes [_ n]
        (t/is (= {:deleted true} (execute-next "purge-project")))))
    (t/is (= {:admitted 1} (th/run-task! :team-purge-scheduler {})))
    (t/is (= {:deleted true} (execute-next "purge-team")))
    (t/is (not (present? :team team-id)))))

(t/deftest profile-without-an-order-keeps-the-verified-handoff
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)]
    (mark-due :profile id)
    (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
    (t/is (= {:deleted true} (execute-next "purge-profile")))
    (t/is (not (present? :profile id)))
    (let [handoff (th/db-get :profile-purge-target {:profile-id id :team-id default-team-id})
          order   (orders/get-deletion-order th/*system* :team default-team-id)]
      (t/is (= default-project-id (:default-project-id handoff)))
      (t/is (= id (:root-id order)))
      (t/is (= (:generation order) (:generation handoff))))))

(t/deftest profile-without-an-order-keeps-a-shared-team
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-insert! :team-profile-rel {:team-id default-team-id :profile-id other :can-edit true})
    (mark-due :profile id)
    (t/is (= {:admitted 1} (th/run-task! :profile-purge-scheduler {})))
    (let [result (execute-next "purge-profile")]
      (t/is (false? (:deleted result)))
      (t/is (string? (:blocked result))))
    (t/is (present? :profile id))
    (t/is (present? :team default-team-id))
    (t/is (empty? (th/db-query :profile-purge-target {:profile-id id})))))
