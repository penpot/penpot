;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.profile-legacy-no-order-test
  (:require
   [app.common.time :as ct]
   [app.db :as db]
   [app.features.purge :as purge]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- get-row [table id]
  (th/db-get table {:id id} {::db/remove-deleted false}))

(defn- mark-due [id]
  (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id id}))

(defn- start-reason-purge []
  (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
  (let [job (first (th/db-query :job {:name "purge-profile" :status "new"}))]
    (th/execute-job th/*system* job)))

(defn- team-job [id]
  (db/exec-one! th/*system* ["SELECT * FROM job WHERE name = 'purge-team'
                              AND status = 'new' AND params->>'team-id' = ?" (str id)]))

(defn- resume [job]
  (th/db-exec! ["UPDATE job SET scheduled_at = clock_timestamp() WHERE id = ?" (:id job)])
  (th/execute-job th/*system* job))

(defn- finish-team [team-id]
  (let [parent (th/execute-job th/*system* (team-job team-id))]
    (t/is (= "retry" (:status parent)))
    (let [projects (th/db-query :job {:name "purge-project" :status "new"})]
      (t/is (seq projects))
      (doseq [job projects]
        (t/is (= {:deleted true} (:result (th/execute-job th/*system* job))))))
    (t/is (= {:deleted true} (:result (resume parent))))))

(t/deftest marked-profile-purges-owned-teams-without-changing-an-existing-deadline
  (let [profile    (th/create-profile* 1)
        id         (:id profile)
        team-id    (:default-team-id profile)
        project-id (:default-project-id profile)
        team       (th/create-team* 2 {:profile-id id})
        earlier    (ct/in-past "2h")]
    (mark-due id)
    (th/db-update! :team {:deleted-at earlier} {:id (:id team)})
    (let [deadline   (:deleted-at (get-row :team (:id team)))
          profile-job (start-reason-purge)]
      (t/is (= "retry" (:status profile-job)))
      (t/is (some? (get-row :profile id)))
      (t/is (= deadline (:deleted-at (get-row :team (:id team)))))
      (t/is (nil? (:deleted-at (get-row :project project-id))))
      (finish-team team-id)
      (finish-team (:id team))
      (t/is (= {:deleted true} (:result (resume profile-job))))
      (t/is (nil? (get-row :profile id))))))

(t/deftest legacy-purge-detaches-owned-job
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        job-id  (th/create-job* :export-binfile {:profile-id id})]
    (mark-due id)
    (let [parent (start-reason-purge)]
      (t/is (= "retry" (:status parent)))
      (finish-team (:default-team-id profile))
      (t/is (= {:deleted true} (:result (resume parent)))))
    (t/is (nil? (get-row :profile id)))
    (t/is (nil? (:profile-id (get-row :job job-id))))
    (t/is (true? (:is-user-job (get-row :job job-id))))))

(t/deftest shared-owned-team-allows-handoff
  (let [profile (th/create-profile* 1)
        other   (th/create-profile* 2)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other) :can-edit true})
    (mark-due id)
    (t/is (= "retry" (:status (start-reason-purge))))
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team team-id))))))

(t/deftest lost-default-ownership-blocks-handoff
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)]
    (mark-due id)
    (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id id})
    (t/is (= {:deleted false :blocked "unverified-defaults"} (:result (start-reason-purge))))
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team team-id))))))

(t/deftest independent-marked-team-remains-eligible-under-due-profile
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:id (th/create-team* 2 {:profile-id id}))]
    (mark-due id)
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (t/is (= "retry" (:status (start-reason-purge))))
    (t/is (some? (get-row :profile id)))
    (t/is (some? (:deleted-at (get-row :team team-id))))
    (t/is (some? (team-job team-id)))))

(t/deftest due-profile-schedules-marked-default-team
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)
        file (:id (th/create-file* 1 {:profile-id id :project-id default-project-id}))]
    (mark-due id)
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id default-team-id})
    (t/is (= "retry" (:status (start-reason-purge))))
    (t/is (some? (get-row :profile id)))
    (t/is (some? (team-job default-team-id)))
    (t/is (nil? (:deleted-at (get-row :project default-project-id))))
    (t/is (nil? (:deleted-at (get-row :file file))))))

(t/deftest due-profile-schedules-marked-team
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        team-id (:id (th/create-team* 2 {:profile-id id}))
        project-id (:id (th/create-project* 2 {:profile-id id :team-id team-id}))]
    (mark-due id)
    (th/db-update! :team {:deleted-at (ct/in-past "1h")} {:id team-id})
    (t/is (= "retry" (:status (start-reason-purge))))
    (t/is (some? (team-job default-team-id)))
    (t/is (some? (team-job team-id)))
    (t/is (nil? (:deleted-at (get-row :project project-id))))))

(t/deftest profile-admission-holds-ownership-lock-through-child-admission
  (let [profile (th/create-profile* 1)
        id      (:id profile)
        team-id (:default-team-id profile)
        schedule purge/schedule-children
        state   (atom nil)
        parent  (atom nil)]
    (mark-due id)
    (with-redefs [purge/schedule-children
                  (fn [cfg parent child params]
                    (reset! state
                            (try
                              (db/tx-run! th/*system*
                                          #(db/exec-one! %
                                                         ["SELECT 1 FROM team_profile_rel WHERE team_id = ? AND profile_id = ? FOR UPDATE NOWAIT"
                                                          team-id id]))
                              (catch java.sql.SQLException cause
                                (.getSQLState cause))))
                    (schedule cfg parent child params))]
      (reset! parent (start-reason-purge))
      (t/is (= "retry" (:status @parent))))
    (t/is (= "55P03" @state))
    (t/is (some? (team-job team-id)))
    (finish-team team-id)
    (t/is (= {:deleted true} (:result (resume @parent))))))

(t/deftest future-and-restored-profiles-are-not-processed
  (let [future   (th/create-profile* 1)
        restored (th/create-profile* 2)]
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id (:id future)})
    (mark-due (:id restored))
    (t/is (= {:admitted 1} (th/run-task! :purge-profile-scheduler {})))
    (let [job (th/db-get :job {:name "purge-profile" :label (str "profile:" (:id restored))})]
      (th/db-update! :profile {:deleted-at nil} {:id (:id restored)})
      (t/is (= {:deleted false} (:result (th/execute-job th/*system* job)))))
    (t/is (= {:admitted 0} (th/run-task! :purge-profile-scheduler {})))
    (t/is (some? (get-row :profile (:id future))))
    (t/is (some? (get-row :profile (:id restored))))))

(t/deftest due-profile-is-discovered-without-an-order
  (let [profile (th/create-profile* 1)
        id      (:id profile)]
    (mark-due id)
    (t/is (= "retry" (:status (start-reason-purge))))
    (t/is (some? (get-row :profile id)))
    (t/is (some? (team-job (:default-team-id profile))))))

(t/deftest due-profile-schedules-team-with-future-deadline
  (let [{:keys [id default-team-id] :as profile} (th/create-profile* 1)]
    (mark-due id)
    (th/db-update! :team {:deleted-at (ct/in-future "1h")} {:id default-team-id})
    (let [deadline (:deleted-at (get-row :team default-team-id))]
      (t/is (= "retry" (:status (start-reason-purge))))
      (t/is (= deadline (:deleted-at (get-row :team (:default-team-id profile)))))
      (t/is (some? (team-job default-team-id))))))

(t/deftest foreign-default-team-reference-blocks-reason-team-purge
  (let [{:keys [id default-team-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-update! :profile {:default-team-id default-team-id} {:id other})
    (mark-due id)
    (t/is (= "retry" (:status (start-reason-purge))))
    (t/is (= "retry" (:status (th/execute-job th/*system* (team-job default-team-id)))))
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team default-team-id))))))

(t/deftest foreign-default-project-reference-blocks-reason-team-purge
  (let [{:keys [id default-team-id default-project-id]} (th/create-profile* 1)
        other (:id (th/create-profile* 2))]
    (th/db-update! :profile {:default-project-id default-project-id} {:id other})
    (mark-due id)
    (t/is (= "retry" (:status (start-reason-purge))))
    (t/is (= "retry" (:status (th/execute-job th/*system* (team-job default-team-id)))))
    (t/is (some? (get-row :profile id)))
    (t/is (nil? (:deleted-at (get-row :team default-team-id))))))

(t/deftest failed-profile-delete-rolls-back-finalization
  (let [profile      (th/create-profile* 1)
        id           (:id profile)
        team-id      (:default-team-id profile)
        delete       db/delete!]
    (mark-due id)
    (let [parent (start-reason-purge)]
      (t/is (= "retry" (:status parent)))
      (finish-team team-id)
      (with-redefs [db/delete! (fn [cfg table where & opts]
                                 (if (and (= :profile table) (= {:id id} where))
                                   (throw (ex-info "rollback" {}))
                                   (apply delete cfg table where opts)))]
        (t/is (= 1 (:retry-num (resume parent)))))
      (t/is (some? (get-row :profile id)))
      (t/is (nil? (get-row :team team-id)))
      (t/is (= {:deleted true} (:result (resume parent)))))
    (t/is (nil? (get-row :profile id)))))
