;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.root-only-profile-purge-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.purge :as purge]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.sql.SQLException
   java.sql.SQLTransientException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- setup
  []
  (let [p (th/create-profile* 1)
        id (:id p)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id id})
    {:profile-id id :team-id (:default-team-id p) :project-id (:default-project-id p)
     :deletion-source {:type :profile :id id}}))

(defn- unlink-in-transaction
  [unlink params]
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn]}]
                (unlink conn params))))

(defn- defaults
  [id]
  (db/exec-one! th/*system* ["SELECT default_team_id, default_project_id FROM profile WHERE id = ?" id]))

(t/deftest final-deletes-commit-with-their-defaults
  (let [{:keys [profile-id team-id project-id] :as path} (setup)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (t/is (true? (purge/unlink-default-project conn path)))
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (db/delete! conn :project {:id project-id})))
    (t/is (= team-id (:default-team-id (defaults profile-id))))
    (t/is (nil? (:default-project-id (defaults profile-id))))
    (t/is (nil? (db/exec-one! th/*system* ["SELECT id FROM project WHERE id = ?" project-id])))
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (t/is (true? (purge/unlink-default-team conn (dissoc path :project-id))))
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (db/delete! conn :team {:id team-id})))
    (t/is (nil? (:default-team-id (defaults profile-id))))
    (t/is (nil? (:default-project-id (defaults profile-id))))
    (t/is (nil? (db/exec-one! th/*system* ["SELECT id FROM team WHERE id = ?" team-id])))))

(t/deftest another-profile-default-blocks-without-clearing-either
  (let [{:keys [profile-id project-id] :as path} (setup)
        other (th/create-profile* 2)]
    (th/db-update! :profile {:default-project-id project-id} {:id (:id other)})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project path)))
    (t/is (= project-id (:default-project-id (defaults profile-id))))
    (t/is (= project-id (:default-project-id (defaults (:id other)))))))

(t/deftest wrong-profile-or-root-is-rejected
  (let [{:keys [profile-id project-id] :as path} (setup)]
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project (assoc path :profile-id (uuid/random)))))
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project (assoc-in path [:deletion-source :id] (uuid/random)))))
    (t/is (= project-id (:default-project-id (defaults profile-id))))))

(t/deftest moved-project-is-rejected
  (let [{:keys [profile-id project-id] :as path} (setup)
        other (th/create-profile* 2)]
    (th/db-update! :project {:team-id (:default-team-id other)} {:id project-id})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project path)))
    (t/is (= project-id (:default-project-id (defaults profile-id))))))

(t/deftest shared-team-allows-verified-default-project
  (let [{:keys [profile-id team-id] :as path} (setup)
        other (th/create-profile* 2)]
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id other)})
    (t/is (true? (unlink-in-transaction purge/unlink-default-project path)))
    (t/is (nil? (:default-project-id (defaults profile-id))))))

(t/deftest locked-profile-is-retryable
  (let [{:keys [profile-id] :as path} (setup)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                  (t/is (thrown? SQLTransientException (unlink-in-transaction purge/unlink-default-project path)))))))

(t/deftest caller-rollback-restores-default
  (let [{:keys [profile-id project-id] :as path} (setup)]
    (try
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (t/is (true? (purge/unlink-default-project conn path)))
                    (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                    (db/delete! conn :project {:id project-id})
                    (throw (ex-info "rollback" {}))))
      (catch clojure.lang.ExceptionInfo _))
    (t/is (= project-id (:default-project-id (defaults profile-id))))
    (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM project WHERE id = ?" project-id])))))

(t/deftest failed-project-delete-rolls-back-default
  (let [{:keys [profile-id project-id] :as path} (setup)
        other (th/create-profile* 2)]
    (t/is (thrown? SQLException
                   (db/tx-run! th/*system*
                               (fn [{:keys [::db/conn]}]
                                 (t/is (true? (purge/unlink-default-project conn path)))
                                 (db/update! conn :profile {:default-project-id project-id} {:id (:id other)})
                                 (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                                 (db/delete! conn :project {:id project-id})))))
    (t/is (= project-id (:default-project-id (defaults profile-id))))
    (t/is (not= project-id (:default-project-id (defaults (:id other)))))
    (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM project WHERE id = ?" project-id])))))

(t/deftest failed-team-delete-rolls-back-default
  (let [{:keys [profile-id team-id project-id] :as path} (setup)
        other (th/create-profile* 2)]
    (th/db-update! :profile {:default-project-id nil} {:id profile-id})
    (th/db-force-delete :project {:id project-id})
    (t/is (thrown? SQLException
                   (db/tx-run! th/*system*
                               (fn [{:keys [::db/conn]}]
                                 (t/is (true? (purge/unlink-default-team conn (dissoc path :project-id))))
                                 (db/update! conn :profile {:default-team-id team-id} {:id (:id other)})
                                 (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                                 (db/delete! conn :team {:id team-id})))))
    (t/is (= team-id (:default-team-id (defaults profile-id))))
    (t/is (not= team-id (:default-team-id (defaults (:id other)))))
    (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM team WHERE id = ?" team-id])))))

(t/deftest team-finalization-rejects-other-project-after-default-cleared
  (let [{:keys [profile-id team-id project-id] :as path} (setup)]
    (th/create-project* 2 {:profile-id profile-id :team-id team-id})
    (th/db-update! :profile {:default-project-id nil} {:id profile-id})
    (th/db-force-delete :project {:id project-id})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-team (dissoc path :project-id))))
    (t/is (= team-id (:default-team-id (defaults profile-id))))))

(t/deftest restored-or-not-yet-due-profile-is-rejected
  (let [{:keys [profile-id project-id] :as path} (setup)]
    (th/db-update! :profile {:deleted-at nil} {:id profile-id})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project path)))
    (th/db-update! :profile {:deleted-at (ct/in-future "24h")} {:id profile-id})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project path)))
    (t/is (= project-id (:default-project-id (defaults profile-id))))))

(t/deftest locked-project-prevents-new-default-reference
  (let [{:keys [project-id] :as path} (setup)
        other (th/create-profile* 2)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (t/is (true? (purge/unlink-default-project conn path)))
                  (t/is (= "55P03"
                           (try
                             (db/tx-run! th/*system*
                                         (fn [{:keys [::db/conn]}]
                                           (db/exec-one! conn ["SET LOCAL lock_timeout = '50ms'"])
                                           (db/update! conn :profile {:default-project-id project-id} {:id (:id other)})))
                             nil
                             (catch SQLException e (.getSQLState e)))))
                  (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                  (db/delete! conn :project {:id project-id})))
    (t/is (not= project-id (:default-project-id (defaults (:id other)))))))

(t/deftest team-finalization-rejects-present-default-project
  (let [{:keys [profile-id team-id] :as path} (setup)]
    (t/is (nil? (unlink-in-transaction purge/unlink-default-team (dissoc path :project-id))))
    (t/is (= team-id (:default-team-id (defaults profile-id))))))

(t/deftest unverified-project-owner-is-rejected
  (let [{:keys [profile-id project-id] :as path} (setup)]
    (th/db-update! :project-profile-rel {:is-owner false} {:project-id project-id :profile-id profile-id})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project path)))
    (t/is (= project-id (:default-project-id (defaults profile-id))))))

(t/deftest shared-default-project-is-rejected
  (let [{:keys [profile-id project-id] :as path} (setup)
        other (th/create-profile* 2)]
    (th/db-insert! :project-profile-rel {:project-id project-id :profile-id (:id other)})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project path)))
    (t/is (= project-id (:default-project-id (defaults profile-id))))))

(t/deftest due-profile-can-clear-its-verified-default
  (let [{:keys [profile-id project-id] :as path} (setup)]
    (t/is (true? (unlink-in-transaction purge/unlink-default-project path)))
    (t/is (nil? (:default-project-id (defaults profile-id))))
    (t/is (some? (th/db-get :project {:id project-id} {::db/remove-deleted false})))))

(t/deftest another-profile-team-default-blocks-finalization
  (let [{:keys [profile-id team-id] :as path} (setup)
        other (th/create-profile* 2)]
    (th/db-update! :profile {:default-project-id nil} {:id profile-id})
    (th/db-update! :profile {:default-team-id team-id} {:id (:id other)})
    (th/db-force-delete :project {:id (:project-id path)})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-team (dissoc path :project-id))))
    (t/is (= team-id (:default-team-id (defaults profile-id))))
    (t/is (= team-id (:default-team-id (defaults (:id other)))))))

(t/deftest mismatched-default-team-blocks-default-project
  (let [{:keys [profile-id project-id] :as path} (setup)
        other (th/create-profile* 2)]
    (th/db-update! :profile {:default-team-id (:default-team-id other)} {:id profile-id})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project path)))
    (t/is (= project-id (:default-project-id (defaults profile-id))))))

(t/deftest nondefault-projects-and-team-are-deleted-before-defaults
  (let [{:keys [profile-id team-id project-id] :as path} (setup)
        team       (th/create-team* 2 {:profile-id profile-id})
        other-team (:id team)
        other-proj (:default-project-id team)
        sibling    (:id (th/create-project* 3 {:profile-id profile-id :team-id team-id}))
        expected   (defaults profile-id)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (when (t/is (true? (purge/unlink-default-project conn (assoc path :project-id sibling))))
                    (db/delete! conn :project {:id sibling}))))
    (t/is (nil? (db/exec-one! th/*system* ["SELECT id FROM project WHERE id = ?" sibling])))
    (t/is (= expected (defaults profile-id)))
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (when (t/is (true? (purge/unlink-default-project conn
                                                                   (assoc path :team-id other-team :project-id other-proj))))
                    (db/delete! conn :project {:id other-proj}))))
    (t/is (nil? (db/exec-one! th/*system* ["SELECT id FROM project WHERE id = ?" other-proj])))
    (t/is (= expected (defaults profile-id)))
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (when (t/is (true? (purge/unlink-default-team conn
                                                                (assoc (dissoc path :project-id) :team-id other-team))))
                    (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                    (db/delete! conn :team {:id other-team}))))
    (t/is (nil? (db/exec-one! th/*system* ["SELECT id FROM team WHERE id = ?" other-team])))
    (t/is (= expected (defaults profile-id)))
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (when (t/is (true? (purge/unlink-default-project conn path)))
                    (db/delete! conn :project {:id project-id}))))
    (t/is (nil? (:default-project-id (defaults profile-id))))
    (t/is (= team-id (:default-team-id (defaults profile-id))))
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (when (t/is (true? (purge/unlink-default-team conn (dissoc path :project-id))))
                    (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                    (db/delete! conn :team {:id team-id}))))
    (t/is (nil? (:default-team-id (defaults profile-id))))))

(t/deftest nondefault-project-delete-rollback-keeps-defaults-and-target
  (let [{:keys [profile-id] :as path} (setup)
        team     (th/create-team* 2 {:profile-id profile-id})
        project  (:default-project-id team)
        expected (defaults profile-id)]
    (try
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (when (t/is (true? (purge/unlink-default-project conn
                                                                     (assoc path :team-id (:id team) :project-id project))))
                      (db/delete! conn :project {:id project})
                      (throw (ex-info "rollback" {})))))
      (catch clojure.lang.ExceptionInfo _))
    (t/is (= expected (defaults profile-id)))
    (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM project WHERE id = ?" project])))))

(t/deftest another-profile-reference-blocks-nondefault-project
  (let [{:keys [profile-id team-id] :as path} (setup)
        other    (th/create-profile* 2)
        project  (:id (th/create-project* 3 {:profile-id profile-id :team-id team-id}))
        expected (defaults profile-id)]
    (th/db-update! :profile {:default-project-id project} {:id (:id other)})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-project (assoc path :project-id project))))
    (t/is (= expected (defaults profile-id)))
    (t/is (= project (:default-project-id (defaults (:id other)))))))

(t/deftest another-profile-reference-blocks-nondefault-team
  (let [{:keys [profile-id] :as path} (setup)
        team     (th/create-team* 2 {:profile-id profile-id})
        team-id  (:id team)
        other    (th/create-profile* 2)
        expected (defaults profile-id)]
    (th/db-force-delete :project {:id (:default-project-id team)})
    (th/db-update! :profile {:default-team-id team-id} {:id (:id other)})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-team (assoc (dissoc path :project-id) :team-id team-id))))
    (t/is (= expected (defaults profile-id)))
    (t/is (= team-id (:default-team-id (defaults (:id other)))))))

(t/deftest default-team-with-a-project-in-another-team-is-rejected
  (let [{:keys [profile-id team-id project-id] :as path} (setup)
        team (th/create-team* 2 {:profile-id profile-id})]
    (th/db-update! :profile {:default-project-id (:default-project-id team)} {:id profile-id})
    (th/db-force-delete :project {:id project-id})
    (t/is (nil? (unlink-in-transaction purge/unlink-default-team (dissoc path :project-id))))
    (t/is (= team-id (:default-team-id (defaults profile-id))))))

(t/deftest nondefault-team-delete-rollback-keeps-defaults-and-target
  (let [{:keys [profile-id] :as path} (setup)
        team     (th/create-team* 2 {:profile-id profile-id})
        team-id  (:id team)
        expected (defaults profile-id)]
    (th/db-force-delete :project {:id (:default-project-id team)})
    (try
      (db/tx-run! th/*system*
                  (fn [{:keys [::db/conn]}]
                    (when (t/is (true? (purge/unlink-default-team conn
                                                                  (assoc (dissoc path :project-id) :team-id team-id))))
                      (db/exec-one! conn ["SET LOCAL rules.deletion_protection TO off"])
                      (db/delete! conn :team {:id team-id})
                      (throw (ex-info "rollback" {})))))
      (catch clojure.lang.ExceptionInfo _))
    (t/is (= expected (defaults profile-id)))
    (t/is (some? (db/exec-one! th/*system* ["SELECT id FROM team WHERE id = ?" team-id])))))

(t/deftest autocommit-is-rejected
  (let [path (setup)]
    (db/run! th/*system*
             (fn [{:keys [::db/conn]}]
               (t/is (thrown? clojure.lang.ExceptionInfo
                              (purge/unlink-default-project conn path)))))))
