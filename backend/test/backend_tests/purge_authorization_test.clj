;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.purge-authorization-test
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

(defn- make-path
  []
  (let [profile (th/create-profile* 1)
        project (th/create-project* 1 {:profile-id (:id profile) :team-id (:default-team-id profile)})
        file    (th/create-file* 1 {:profile-id (:id profile) :project-id (:id project)})]
    {:profile-id (:id profile) :team-id (:default-team-id profile)
     :project-id (:id project) :file-id (:id file)}))

(defn- params
  [path root]
  (assoc path :deletion-source {:type root :id (get path (keyword (str (name root) "-id")))}))

(defn- check-file
  [params]
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn]}]
                (purge/get-locked-authorization conn :file params))))

(defn- check-path-reads
  [target id input expected]
  (db/tx-run! th/*system*
              (fn [{:keys [::db/conn]}]
                (let [execute db/exec-one!
                      reads   (atom [])]
                  (with-redefs [db/exec-one! (fn [c [sql param :as query] & [opts]]
                                               (when (= id param)
                                                 (swap! reads conj (boolean (re-find #"FOR UPDATE.*NOWAIT" sql))))
                                               (execute c query opts))]
                    (t/is (some? (purge/get-locked-authorization conn target input)))
                    (t/is (= expected @reads)))))))

(t/deftest profile-target-needs-only-the-locking-read
  (let [{:keys [profile-id]} (make-path)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (check-path-reads :profile profile-id (params {:profile-id profile-id} :profile) [true])))

(t/deftest team-target-needs-only-the-locking-read
  (let [{:keys [team-id]} (make-path)]
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (check-path-reads :team team-id (params {:team-id team-id} :team) [true])))

(t/deftest project-path-is-reread-after-locking
  (let [{:keys [project-id]} (make-path)]
    (th/db-update! :project {:deleted-at (ct/now)} {:id project-id})
    (check-path-reads :project project-id (params {:project-id project-id} :project) [true false])))

(t/deftest changed-joined-path-is-retryable
  (let [{:keys [file-id team-id] :as path} (make-path)
        execute db/exec-one!]
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  ;; Simulate a different project in the fresh snapshot.
                  (with-redefs [db/exec-one! (fn [c [sql param :as query] & [opts]]
                                               (let [row (execute c query opts)]
                                                 (if (and (= file-id param) (not (re-find #"FOR UPDATE" sql)))
                                                   (assoc row :project-id (uuid/random))
                                                   row)))]
                    (t/is (thrown? SQLTransientException
                                   (purge/get-locked-authorization conn :file (params path :team)))))))))

(t/deftest unknown-target-is-ineligible
  (let [input (params (make-path) :team)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (t/is (nil? (purge/get-locked-authorization conn :unknown input)))))))

(t/deftest profile-root-requires-current-exclusive-owner
  (let [{:keys [profile-id team-id] :as path} (make-path)
        member (th/create-profile* 2)
        input  (params path :profile)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (t/is (some? (check-file input)))
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member)})
    (t/is (some? (check-file input)))
    (th/db-update! :team-profile-rel {:is-owner true} {:team-id team-id :profile-id (:id member)})
    (t/is (nil? (check-file input)))))

(t/deftest root-deadline-is-rechecked
  (let [{:keys [team-id] :as path} (make-path)
        input (params path :team)]
    (t/is (nil? (check-file input)))
    (th/db-update! :team {:deleted-at (ct/in-future "24h")} {:id team-id})
    (t/is (nil? (check-file input)))
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (t/is (some? (check-file input)))
    (th/db-update! :team {:deleted-at nil} {:id team-id})
    (t/is (nil? (check-file input)))
    ;; A deletion-source has no generation; a new due mark is a current root.
    (th/db-update! :team {:deleted-at (ct/now)} {:id team-id})
    (t/is (some? (check-file input)))))

(t/deftest path-and-root-must-match
  (let [{:keys [project-id] :as path} (make-path)
        input (params path :team)]
    (th/db-update! :team {:deleted-at (ct/now)} {:id (:team-id path)})
    (t/is (nil? (check-file (assoc input :project-id (uuid/random)))))
    (t/is (nil? (check-file (assoc-in input [:deletion-source :id] (uuid/random)))))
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
                  (t/is (some? (purge/get-locked-authorization conn :profile
                                                               (params {:profile-id profile-id} :profile))))
                  (t/is (some? (purge/get-locked-authorization conn :team
                                                               (params {:team-id team-id} :team))))
                  (t/is (some? (purge/get-locked-authorization conn :project
                                                               (params {:project-id project-id} :project))))
                  (t/is (some? (purge/get-locked-authorization conn :file
                                                               (params {:file-id file-id} :file))))
                  (t/is (some? (purge/get-locked-authorization conn :file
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
                  (th/db-insert! :team-profile-rel {:is-owner true :team-id team-id :profile-id (:id member)})
                  (t/is (= 1 (:n (db/exec-one! conn ["SELECT count(*) AS n FROM team_profile_rel WHERE team_id = ?" team-id]))))
                  (t/is (= :purge-authorization-invalid-transaction
                           (error-code #(purge/get-locked-authorization conn :file (params path :profile)))))))
    (t/is (nil? (check-file (params path :profile))))))

(t/deftest serializable-is-rejected
  (let [path (make-path)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/exec-one! conn ["SET TRANSACTION ISOLATION LEVEL SERIALIZABLE"])
                  (t/is (= :purge-authorization-invalid-transaction
                           (error-code #(purge/get-locked-authorization conn :file (params path :profile)))))))))

(t/deftest autocommit-is-rejected
  (let [path (make-path)]
    (db/run! th/*system*
             (fn [{:keys [::db/conn]}]
               (t/is (= :purge-authorization-invalid-transaction
                        (error-code #(purge/get-locked-authorization conn :file (params path :profile)))))))))

(t/deftest uncommitted-membership-insertion-is-retryable
  (let [{:keys [profile-id team-id] :as path} (make-path)
        member (th/create-profile* 2)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/insert! conn :team-profile-rel {:team-id team-id :profile-id (:id member)})
                  (t/is (thrown? SQLTransientException (check-file (params path :profile))))))
    (t/is (some? (check-file (params path :profile))))))

(t/deftest authorization-lock-prevents-membership-insertion
  (let [{:keys [profile-id team-id] :as path} (make-path)
        member (th/create-profile* 2)]
    (th/db-update! :profile {:deleted-at (ct/now)} {:id profile-id})
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (t/is (some? (purge/get-locked-authorization conn :file (params path :profile))))
                  (t/is (= "55P03"
                           (try
                             (db/tx-run! th/*system*
                                         (fn [{:keys [::db/conn]}]
                                           (db/exec-one! conn ["SET LOCAL lock_timeout = '1ms'"])
                                           (db/insert! conn :team-profile-rel {:team-id team-id :profile-id (:id member)})))
                             nil
                             (catch SQLException e (.getSQLState e)))))))
    (th/db-insert! :team-profile-rel {:team-id team-id :profile-id (:id member)})
    (t/is (some? (check-file (params path :profile))))))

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
