;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.root-only-legacy-safety-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-changes :as fchanges]
   [app.features.logical-deletion :as ldel]
   [app.jobs :as jobs]
   [app.rpc :as-alias rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-row [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- mark-team [id]
  (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- restore-stream [profile file-id]
  (:result (th/command! {::th/type :restore-deleted-team-files
                         ::rpc/profile-id (:id profile)
                         :team-id (:default-team-id profile)
                         :ids #{file-id}})))

(defn- consume-restore [stream]
  (let [[event ids] (last (th/consume-sse stream))]
    (t/is (= :end event))
    ids))

(defn- mark-object [object id at]
  (th/db-update! object {:deleted-at at} {:id id}))

(defn- check-stale-restore [object change-deadline]
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        target-id  (if (= object :file) file-id project-id)]
    (mark-object object target-id (ct/in-future "48h"))
    (let [at         (:deleted-at (get-row object target-id))
          new-at     (if change-deadline (ct/plus at "1h") at)
          stale      (restore-stream profile file-id)
          fresh      (restore-stream profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (consume-restore fresh))))
      (t/is (nil? (:deleted-at (get-row object target-id))))
      (mark-object object target-id new-at)
      (t/is (= new-at (:deleted-at (get-row object target-id))))
      (t/is (= #{file-id} (with-redefs [cf/flags #{}]
                            (consume-restore stale))))
      (t/is (nil? (:deleted-at (get-row object target-id)))))))

(defn- check-current-restore [object]
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        file-id    (:id (th/create-file* 1 {:profile-id (:id profile) :project-id project-id}))
        target-id  (if (= object :file) file-id project-id)]
    (mark-object object target-id (ct/in-future "48h"))
    (let [stream (restore-stream profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (consume-restore stream))))
      (t/is (nil? (:deleted-at (get-row object target-id)))))))

(t/deftest file-restore-accepts-redeletion-with-same-deadline
  (check-stale-restore :file false))

(t/deftest file-restore-accepts-redeletion-with-changed-deadline
  (check-stale-restore :file true))

(t/deftest project-restore-accepts-redeletion-with-same-deadline
  (check-stale-restore :project false))

(t/deftest project-restore-accepts-redeletion-with-changed-deadline
  (check-stale-restore :project true))

(t/deftest current-file-restore-succeeds
  (check-current-restore :file))

(t/deftest current-project-restore-succeeds
  (check-current-restore :project))

(t/deftest restore-rechecks-the-file-path
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:default-team-id profile)})
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [stream (restore-stream profile file-id)]
      (th/db-update! :file {:project-id (:id project)} {:id file-id})
      (t/is (= #{file-id} (consume-restore stream)))
      (t/is (nil? (:deleted-at (get-row :file file-id)))))))

(t/deftest restore-rechecks-the-deadline
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [stream (restore-stream profile file-id)]
      (mark-object :file file-id (ct/in-past "1h"))
      (let [[event data] (last (th/consume-sse stream))]
        (t/is (= :error event))
        (t/is (= :restore-deadline-expired (:code data)))
        (t/is (some? (:deleted-at (get-row :file file-id))))))))

(t/deftest restore-rechecks-current-permissions
  (let [profile (th/create-profile* 1)
        team-id (:default-team-id profile)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [stream (restore-stream profile file-id)]
      (th/db-update! :team-profile-rel {:is-owner false :is-admin false :can-edit false}
                     {:team-id team-id :profile-id (:id profile)})
      (let [[event data] (last (th/consume-sse stream))]
        (t/is (= :error event))
        (t/is (= :object-not-found (:code data)))
        (t/is (some? (:deleted-at (get-row :file file-id))))))))

(t/deftest current-legacy-file-restore-succeeds
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [stream (restore-stream profile file-id)]
      (with-redefs [cf/flags #{}]
        (t/is (= #{file-id} (consume-restore stream))))
      (t/is (nil? (:deleted-at (get-row :file file-id)))))))

(t/deftest restore-has-no-job-definition-or-ledger-entry
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (t/is (not (contains? (jobs/get-defs th/*system*) :restore-deleted-team-files)))
    (t/is (= #{file-id} (consume-restore (restore-stream profile file-id))))
    (t/is (empty? (th/db-query :job {:name "restore-deleted-team-files"})))))

(t/deftest profile-purge-cannot-orphan-a-shared-marked-team
  (let [owner   (th/create-profile* 1)
        member  (th/create-profile* 2)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))
        get-job #(db/exec-one! th/*system* ["SELECT id FROM job WHERE name = 'purge-team'
                                            AND status = 'new' AND params->>'team-id' = ?"
                                            (str team-id)])]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member) :can-edit true})
    (mark-team team-id)
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (with-redefs [cf/flags #{}]
      (t/is (nil? (get-job)))
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-profile" :status "new"}))]
        (t/is (= "retry" (:status (th/execute-job th/*system* job))))))
    (t/is (some? (get-row :profile (:id owner))))
    (t/is (true? (:is-owner (th/db-get :team-profile-rel {:team-id team-id :profile-id (:id owner)}))))
    (t/is (some? (th/db-get :team-profile-rel {:team-id team-id :profile-id (:id member)})))
    (t/is (some? (:deleted-at (get-row :team team-id))))
    (t/is (= {:type "profile" :id (str (:id owner))}
             (get-in (jobs/get-job th/*system* (:id (get-job))) [:params :deletion-source])))))

(t/deftest cleanup-locks-files-even-in-a-due-shared-team
  (let [owner      (th/create-profile* 1)
        member-id  (:id (th/create-profile* 2))
        team       (th/create-team* 1 {:profile-id (:id owner)})
        team-id    (:id team)
        project-id (:default-project-id team)
        file-id    (:id (th/create-file* 1 {:profile-id (:id owner) :project-id project-id}))]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id member-id})
    (mark-team team-id)
    (mark-object :profile (:id owner) (ct/in-past "2h"))
    (db/tx-run! th/*system*
                (fn [cfg]
                  (let [row {:file-id file-id}]
                    (t/is (= [row] (ldel/lock-files-for-cleanup cfg [row {:file-id (uuid/next)}]))))))))

(t/deftest due-profile-schedules-sole-owned-marked-team
  (let [owner   (th/create-profile* 1)
        team-id (:id (th/create-team* 1 {:profile-id (:id owner)}))
        project (:id (th/create-project* 1 {:profile-id (:id owner) :team-id team-id}))]
    (mark-team team-id)
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (with-redefs [cf/flags #{}]
      (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
      (let [job (first (th/db-query :job {:name "purge-profile" :status "new"}))]
        (t/is (= "retry" (:status (th/execute-job th/*system* job))))))
    (t/is (some? (get-row :profile (:id owner))))
    (t/is (some? (get-row :team team-id)))
    (t/is (some? (:deleted-at (get-row :team team-id))))
    (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM job WHERE name = 'purge-team'
                                             AND status = 'new' AND params->>'team-id' = ?"
                                            (str team-id)])))
    (t/is (nil? (:deleted-at (get-row :project project))))))

(t/deftest restore-waits-for-stream-consumption
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [stream (restore-stream profile file-id)]
      (t/is (some? (:deleted-at (get-row :file file-id))))
      (t/is (= #{file-id} (consume-restore stream)))
      (t/is (nil? (:deleted-at (get-row :file file-id)))))))

(t/deftest restore-accepts-a-changed-deadline
  (let [profile (th/create-profile* 1)
        file-id (:id (th/create-file* 1 {:profile-id (:id profile)
                                         :project-id (:default-project-id profile)}))]
    (mark-object :file file-id (ct/in-future "48h"))
    (let [stream (restore-stream profile file-id)]
      (mark-object :file file-id (ct/in-future "72h"))
      (t/is (= #{file-id} (with-redefs [cf/flags #{}] (consume-restore stream))))
      (t/is (nil? (:deleted-at (get-row :file file-id)))))))

(t/deftest unselected-files-keep-the-project-deadline-and-are-discovered
  (let [profile    (th/create-profile* 1)
        project-id (:id (th/create-project* 1 {:profile-id (:id profile)
                                               :team-id (:default-team-id profile)}))
        opts       {:profile-id (:id profile) :project-id project-id}
        selected   (:id (th/create-file* 2 opts))
        sibling    (:id (th/create-file* 3 opts))
        revision   (uuid/next)
        deadline   (ct/truncate (ct/in-future "1h") :micros)]
    (th/db-update! :project {:deleted-at deadline} {:id project-id})
    (th/insert-history {:id revision :file-id sibling :revn 1 :kind fchanges/revision-kind}
                       {:type "revision"})
    (t/is (= #{selected} (consume-restore (restore-stream profile selected))))
    (t/is (nil? (:deleted-at (get-row :project project-id))))
    (t/is (nil? (:deleted-at (get-row :file selected))))
    (t/is (= deadline (:deleted-at (get-row :file sibling))))
    (t/is (nil? (:deleted-at (th/db-get :file-change {:file-id sibling :id revision}
                                        {::db/remove-deleted false}))))
    (t/is (nil? (:deleted-at (th/db-get :file-data {:file-id sibling :id revision}
                                        {::db/remove-deleted false}))))
    (t/is (= {:admitted 0} (th/run-task! :purge-file-scheduler)))
    (th/db-exec! ["UPDATE file SET deleted_at = clock_timestamp() - interval '1 second' WHERE id = ?" sibling])
    (t/is (= {:admitted 1} (th/run-task! :purge-file-scheduler)))
    (let [job-def (jobs/get-job-def (jobs/get-defs th/*system*) :purge-file)
          jobs    (th/db-query :job {:name "purge-file" :status "new"})
          roots   (into #{} (map #(-> (jobs/decode-params job-def (:params %)) :deletion-source :id)) jobs)]
      (t/is (= #{sibling} roots)))))
