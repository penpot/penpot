;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-payload-compatibility-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.jobs :as jobs]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- submit
  [job params]
  (jobs/submit th/*system* {::jobs/name job ::jobs/queue :purge ::jobs/params params}))

(defn- execute
  [id]
  (th/execute-job th/*system* (th/db-get :job {:id id})))

(defn- get-row
  [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(t/deftest generated-profile-does-not-consume-a-due-root
  (let [{:keys [id]} (th/create-profile* 1)
        generation (uuid/next)]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id})
    (t/is (= {:deleted false}
             (:result (execute (submit :purge-profile {:profile-id id :generation generation})))))
    (t/is (some? (get-row :profile id)))
    (let [result (th/run-task! :purge-profile-scheduler)]
      (t/is (= 1 (:admitted result)))
      (let [job (first (th/db-query :job {:name "purge-profile" :status "new"}))
            job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-profile)
            params (jobs/decode-params job-def (db/decode-json-pgobject (:params job)))]
        (t/is (= {:version 1 :root {:type :profile :id id}} (:reason params)))
        (t/is (= "retry" (:status (execute (:id job)))))))))

(t/deftest generated-child-does-not-consume-the-due-team
  (let [{profile-id :id} (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id profile-id}))
        project-id (:id (th/create-project* 1 {:profile-id profile-id :team-id team-id}))
        file-id (:id (th/create-file* 1 {:profile-id profile-id :project-id project-id}))
        params {:team-id team-id :project-id project-id :file-id file-id :generation (uuid/next)}]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (t/is (= {:deleted false} (:result (execute (submit :purge-file params)))))
    (t/is (some? (get-row :file file-id)))
    (t/is (= {:admitted 1} (th/run-task! :purge-team-scheduler)))
    (let [job (first (th/db-query :job {:name "purge-team" :status "new"}))]
      (t/is (= "retry" (:status (execute (:id job)))))
      (t/is (seq (th/db-query :job {:name "purge-project" :status "new"}))))))

(t/deftest moved-child-is-not-deleted-by-old-generated-payload
  (let [{profile-id :id} (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id profile-id}))
        project-id (:id (th/create-project* 1 {:profile-id profile-id :team-id team-id}))
        file-id (:id (th/create-file* 1 {:profile-id profile-id :project-id project-id}))
        other (:default-project-id (th/create-profile* 2))
        params {:team-id team-id :project-id project-id :file-id file-id :generation (uuid/next)}]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (th/db-update! :file {:project-id other} {:id file-id})
    (t/is (= {:deleted false} (:result (execute (submit :purge-file params)))))
    (t/is (= other (:project-id (get-row :file file-id))))))

(t/deftest legacy-and-stale-generated-payloads-do-not-delete-live-targets
  (let [{:keys [id default-project-id]} (th/create-profile* 1)]
    (t/is (= {:deleted false}
             (:result (execute (submit :purge-profile {:profile-id id :legacy true})))))
    (t/is (= {:deleted false}
             (:result (execute (submit :purge-project {:project-id default-project-id
                                                       :generation (uuid/next)})))))
    (t/is (some? (get-row :profile id)))
    (t/is (some? (get-row :project default-project-id)))))

(t/deftest due-team-and-font-ignore-old-payloads
  (let [{profile-id :id} (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id profile-id}))
        font-id (:id (th/db-insert! :team-font-variant
                                    {:id (uuid/next) :team-id team-id :font-id (uuid/next)
                                     :font-family "Fixture" :font-weight 400 :font-style "normal"}))
        generation (uuid/next)]
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (t/is (= {:deleted false}
             (:result (execute (submit :purge-team {:team-id team-id :legacy true})))))
    (t/is (= {:deleted false}
             (:result (execute (submit :purge-team-font-variant
                                       {:team-id team-id :font-variant-id font-id
                                        :generation generation})))))
    (t/is (some? (get-row :team team-id)))
    (t/is (some? (get-row :team-font-variant font-id)))))
