;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARIA SL

(ns backend-tests.purge-authorization-test
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.db :as db]
   [app.features.deletion-model :as model]
   [app.tasks.purge-authorization :as auth]
   [backend-tests.helpers :as th]
   [clojure.test :as t])
  (:import
   java.sql.SQLException
   java.sql.SQLTransientException))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- make-path
  []
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})]
    {:profile-id (:id profile) :team-id (:default-team-id profile)
     :project-id (:id project) :file-id (:id file)}))

(defn- params
  [path root]
  (assoc path :reason {:version 1 :root {:type root :id (get path (keyword (str (name root) "-id")))}}))

(defn- check-file
  [params]
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn]}]
                (auth/get-locked-authorization conn :file params))))

(t/deftest profile-root-requires-current-exclusive-owner
  (let [{:keys [profile-id team-id] :as path} (make-path)
        member (th/create-profile* 2)
        input  (params path :profile)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (t/is (some? (check-file input)))
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member)})
    (t/is (nil? (check-file input)))))

(t/deftest root-deadline-and-marker-are-rechecked
  (let [{:keys [team-id] :as path} (make-path)
        input (params path :team)]
    (t/is (nil? (check-file input)))
    (th/db-update! :team {:deleted-at (ct/in-future "24h")} {:id team-id})
    (t/is (nil? (check-file input)))
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (t/is (false? (:root-only (check-file input))))
    (model/record th/*system* :team team-id)
    (t/is (true? (:root-only (check-file input))))
    (th/db-update! :team {:deleted-at nil} {:id team-id})
    (t/is (nil? (check-file input)))
    ;; A reason has no generation; a new due mark is a current root.
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (t/is (some? (check-file input)))))

(t/deftest path-and-root-must-match
  (let [{:keys [project-id] :as path} (make-path)
        input (params path :team)]
    (th/db-update! :team {:deleted-at (ct/now)} {:id (:team-id path)})
    (t/is (nil? (check-file (assoc input :project-id (uuid/random)))))
    (t/is (nil? (check-file (assoc-in input [:reason :root :id] (uuid/random)))))
    (t/is (nil? (check-file (assoc input :file-id (uuid/random)))))
    (th/db-update! :project {:team-id (:default-team-id (th/create-profile* 2))} {:id project-id})
    (t/is (nil? (check-file input)))))

(t/deftest locked-path-is-retryable
  (let [{:keys [project-id] :as path} (make-path)
        input (params path :team)]
    (th/db-update! :team {:deleted-at (ct/now)} {:id (:team-id path)})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM project WHERE id = ? FOR UPDATE" project-id])
                  (t/is (thrown? SQLTransientException (check-file input)))))))

(t/deftest locked-membership-is-retryable
  (let [{:keys [profile-id team-id] :as path} (make-path)
        input (params path :profile)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT team_id FROM team_profile_rel WHERE team_id = ? FOR UPDATE" team-id])
                  (t/is (thrown? SQLTransientException (check-file input)))))))

(t/deftest independent-roots-and-target-types
  (let [{:keys [profile-id team-id project-id file-id]} (make-path)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (th/db-update! :project {:deleted-at (ct/now)} {:id project-id})
    (th/db-update! :file {:deleted-at (ct/now)} {:id file-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (t/is (some? (auth/get-locked-authorization conn :profile
                                                              (params {:profile-id profile-id} :profile))))
                  (t/is (some? (auth/get-locked-authorization conn :team
                                                              (params {:team-id team-id} :team))))
                  (t/is (some? (auth/get-locked-authorization conn :project
                                                              (params {:project-id project-id} :project))))
                  (t/is (some? (auth/get-locked-authorization conn :file
                                                              (params {:file-id file-id} :file))))
                  (t/is (some? (auth/get-locked-authorization conn :file
                                                              (params {:file-id file-id :project-id project-id} :project))))))))

(t/deftest profile-root-requires-owner-role
  (let [{:keys [profile-id team-id] :as path} (make-path)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (th/db-update! :team-profile-rel {:is-owner false} {:team-id team-id :profile-id profile-id})
    (t/is (nil? (check-file (params path :profile))))))

(t/deftest profile-lock-contention-is-retryable
  (let [{:keys [profile-id] :as path} (make-path)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SELECT id FROM profile WHERE id = ? FOR UPDATE" profile-id])
                  (t/is (thrown? SQLTransientException (check-file (params path :profile))))))))

(defn- error-code
  [f]
  (try
    (f)
    nil
    (catch clojure.lang.ExceptionInfo e
      (:code (ex-data e)))))

(t/deftest stale-repeatable-read-snapshot-is-rejected
  (let [{:keys [profile-id team-id] :as path} (make-path)
        member (th/create-profile* 2)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SET TRANSACTION ISOLATION LEVEL REPEATABLE READ"])
                  (t/is (= 1 (:n (db/exec-one! conn ["SELECT count(*) AS n FROM team_profile_rel WHERE team_id = ?" team-id]))))
                  (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member)})
                  (t/is (= 1 (:n (db/exec-one! conn ["SELECT count(*) AS n FROM team_profile_rel WHERE team_id = ?" team-id]))))
                  (t/is (= :purge-authorization-invalid-transaction
                           (error-code #(auth/get-locked-authorization conn :file (params path :profile)))))))
    (t/is (nil? (check-file (params path :profile))))))

(t/deftest serializable-is-rejected
  (let [path (make-path)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SET TRANSACTION ISOLATION LEVEL SERIALIZABLE"])
                  (t/is (= :purge-authorization-invalid-transaction
                           (error-code #(auth/get-locked-authorization conn :file (params path :profile)))))))))

(t/deftest autocommit-is-rejected
  (let [path (make-path)]
    (db/run! th/*system*
             (fn [{:keys [::db/conn]}]
               (t/is (= :purge-authorization-invalid-transaction
                        (error-code #(auth/get-locked-authorization conn :file (params path :profile)))))))))

(t/deftest uncommitted-membership-insertion-is-retryable
  (let [{:keys [profile-id team-id] :as path} (make-path)
        member (th/create-profile* 2)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/insert! conn :team-profile-rel {:team-id team-id :profile-id (:id member)})
                  (t/is (thrown? SQLTransientException (check-file (params path :profile))))))
    (t/is (nil? (check-file (params path :profile))))))

(t/deftest authorization-lock-prevents-membership-insertion
  (let [{:keys [profile-id team-id] :as path} (make-path)
        member (th/create-profile* 2)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (t/is (some? (auth/get-locked-authorization conn :file (params path :profile))))
                  (t/is (= "55P03"
                           (try
                             (db/tx-run! th/*system*
                                         (fn [{:keys [::db/conn]}]
                                           (db/exec-one! conn ["SET LOCAL lock_timeout = '1ms'"])
                                           (db/insert! conn :team-profile-rel {:team-id team-id :profile-id (:id member)})))
                             nil
                             (catch SQLException e (.getSQLState e)))))))
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member)})
    (t/is (nil? (check-file (params path :profile))))))

(t/deftest uncommitted-owner-change-is-retryable
  (let [{:keys [profile-id team-id] :as path} (make-path)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/update! conn :team-profile-rel {:is-owner false} {:team-id team-id :profile-id profile-id})
                  (t/is (thrown? SQLTransientException (check-file (params path :profile))))))
    (t/is (nil? (check-file (params path :profile))))))

(t/deftest uncommitted-file-move-is-retryable
  (let [{:keys [file-id team-id] :as path} (make-path)
        profile (th/create-profile* 2)
        input   (params path :team)]
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/update! conn :file {:project-id (:default-project-id profile)} {:id file-id})
                  (t/is (thrown? SQLTransientException (check-file input)))))
    (t/is (nil? (check-file input)))))

(t/deftest uncommitted-root-restore-is-retryable
  (let [{:keys [team-id] :as path} (make-path)
        input (params path :team)]
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/update! conn :team {:deleted-at nil} {:id team-id})
                  (t/is (thrown? SQLTransientException (check-file input)))))
    (t/is (nil? (check-file input)))))
