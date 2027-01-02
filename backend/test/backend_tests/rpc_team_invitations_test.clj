;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-team-invitations-test
  (:require
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.features.file-lifecycle :as lifecycle]
   [app.features.purge :as purge]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.teams :as teams]
   [app.rpc.permissions :as perms]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- setup-request []
  (let [owner     (th/create-profile* 1 {:is-active true :email "owner@bar.com"})
        requester (th/create-profile* 2 {:is-active true :email "requester@bar.com"})
        team      (th/create-team* 1 {:profile-id (:id owner)})
        project   (th/create-project* 1 {:profile-id (:id owner) :team-id (:id team)})
        file      (th/create-file* 1 {:profile-id (:id owner) :project-id (:id project)})]
    {:owner owner :requester requester :team team :project project :file file}))

(defn- request-access [ctx params]
  (th/command! (merge {::th/type :create-team-access-request
                       ::rpc/profile-id (get-in ctx [:requester :id])}
                      params)))

(defn- assert-rejected [ctx params mock]
  (let [out (request-access ctx params)]
    (t/is (= :not-found (-> out :error ex-data :type)))
    (t/is (= :object-not-found (-> out :error ex-data :code)))
    (t/is (empty? (th/db-query :team-access-request {:requester-id (get-in ctx [:requester :id])})))
    (t/is (zero? (:call-count @mock)))))

(defn- mark-profile-root [ctx]
  (let [id (get-in ctx [:owner :id])]
    (th/db-update! :profile {:deleted-at (ct/in-future "24h")} {:id id})))

(defn- invite [{:keys [owner requester team]}]
  (th/command! {::th/type :create-team-invitations
                ::rpc/profile-id (:id owner)
                :team-id (:id team)
                :emails [(:email requester)]
                :role :editor}))

(defn- pending-invitation [{:keys [requester] :as ctx}]
  (with-redefs [cf/flags #{:email-verification}]
    (let [out (invite ctx)]
      (t/is (th/success? out))
      {::th/type :verify-token
       ::rpc/profile-id (:id requester)
       :token (first (get-in out [:result :invitations]))})))

(defn- assert-hidden [out {:keys [team requester]}]
  (t/is (= {:type :not-found :code :object-not-found}
           (select-keys (ex-data (:error out)) [:type :code])))
  (t/is (empty? (th/db-query :team-profile-rel {:team-id (:id team) :profile-id (:id requester)}))))

(t/deftest pending-invitation-cannot-reopen-hidden-team
  (let [{:keys [requester team] :as ctx} (setup-request)
        accept                          (pending-invitation ctx)
        invitation                      {:team-id (:id team) :email-to (:email requester)}]
    (th/db-update! :profile {:is-active false} {:id (:id requester)})
    (mark-profile-root ctx)
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [audit {:target 'app.loggers.audit/submit :return nil}
                   nitrate {:target 'app.nitrate/call :return nil}]
        (assert-hidden (th/command! accept) ctx)
        (t/is (zero? (:call-count @audit)))
        (t/is (zero? (:call-count @nitrate)))))
    (t/is (some? (th/db-get :team-invitation invitation)))
    (t/is (false? (:is-active (th/db-get :profile {:id (:id requester)}))))))

(t/deftest pending-invitation-cannot-reopen-shared-team-during-purge
  (let [{:keys [owner requester team] :as ctx} (setup-request)
        member                                 (th/create-profile* 3)
        accept                                 (pending-invitation ctx)]
    (th/create-team-role* {:team-id (:id team) :profile-id (:id member) :role :editor})
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (th/run-task! :purge-profile {:profile-id (:id owner) :deletion-source {:type :profile :id (:id owner)}})
    (assert-hidden (th/command! accept) ctx)
    (t/is (some? (th/db-get :team-invitation {:team-id (:id team) :email-to (:email requester)})))))

(t/deftest marked-recipient-cannot-accept-an-invitation
  (let [{:keys [team requester] :as ctx} (setup-request)
        accept                          (pending-invitation ctx)]
    (th/db-update! :profile {:deleted-at (ct/in-future "24h") :is-active false} {:id (:id requester)})
    (t/is (= :pending (get-in (th/command! accept) [:result :state])))
    (t/is (some? (th/db-get :team-invitation {:team-id (:id team) :email-to (:email requester)})))
    (t/is (empty? (th/db-query :team-profile-rel {:team-id (:id team) :profile-id (:id requester)})))
    (t/is (false? (:is-active (th/db-get :profile {:id (:id requester)} {::db/remove-deleted false}))))))

(t/deftest replacement-profile-does-not-inherit-a-marked-requesters-access-request
  (let [{:keys [team requester] :as ctx} (setup-request)]
    (t/is (th/success? (request-access ctx {:team-id (:id team)})))
    (th/db-update! :profile {:deleted-at (ct/in-future "24h")} {:id (:id requester)})
    (let [replacement (th/create-profile* 3 {:email (:email requester) :is-active true})
          accept      (pending-invitation ctx)]
      (t/is (= 1 (count (th/db-query :team-profile-rel {:team-id (:id team)}))))
      (t/is (th/success? (th/command! (assoc accept ::rpc/profile-id (:id replacement)))))
      (t/is (some? (th/db-get :team-profile-rel {:team-id (:id team) :profile-id (:id replacement)})))
      (t/is (nil? (th/db-get :team-profile-rel {:team-id (:id team) :profile-id (:id requester)}))))))

(t/deftest pending-invitation-between-child-purges
  (let [{:keys [owner team project file] :as ctx} (setup-request)
        accept                                    (pending-invitation ctx)
        params                                    {:file-id (:id file)
                                                   :project-id (:id project)
                                                   :team-id (:id team)
                                                   :deletion-source {:type :profile :id (:id owner)}}]
    (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id (:id owner)})
    (let [id (purge/submit-job th/*system* :file (:id file) params)]
      (th/execute-job th/*system* {:id id}))
    (t/is (nil? (th/db-get :file {:id (:id file)} {::db/remove-deleted false})))
    (t/is (some? (th/db-get :project {:id (:id project)})))
    (assert-hidden (th/command! accept) ctx)))

(t/deftest pending-invitation-while-owner-mark-is-uncommitted
  (let [{:keys [owner] :as ctx} (setup-request)
        accept                  (pending-invitation ctx)]
    (db/tx-run! th/*system*
                (fn [{:keys [::db/conn]}]
                  (db/update! conn :profile {:deleted-at (ct/in-future "24h")} {:id (:id owner)})
                  (t/is (instance? java.sql.SQLTransientException (:error (th/command! accept))))))
    (assert-hidden (th/command! accept) ctx)))

(t/deftest accepted-invitation-blocks-owner-deletion
  (let [{:keys [owner] :as ctx} (setup-request)
        accept                  (pending-invitation ctx)
        add-member              teams/add-profile-to-team!]
    (with-redefs [teams/add-profile-to-team!
                  (fn [& args]
                    (let [result (apply add-member args)]
                      (t/is (thrown? java.sql.SQLTransientException
                                     (db/tx-run! th/*system*
                                                 (fn [{:keys [::db/conn]}]
                                                   (lifecycle/lock-rows db/exec-one! conn
                                                                        ["SELECT id FROM profile WHERE id = ? FOR UPDATE NOWAIT"
                                                                         (:id owner)])))))
                      result))]
      (t/is (th/success? (th/command! accept))))
    (t/is (= :owner-teams-with-people
             (-> (th/command! {::th/type :delete-profile ::rpc/profile-id (:id owner)})
                 :error ex-data :code)))))

(defn- invite-after-permission-check [ctx]
  (let [check teams/check-profile-muted]
    (with-redefs [teams/check-profile-muted
                  (fn [cfg profile]
                    (check cfg profile)
                    (mark-profile-root ctx))]
      (invite ctx))))

(t/deftest direct-admission-rechecks-owner-after-permission-check
  (let [ctx (setup-request)]
    (with-redefs [cf/flags #{}]
      (assert-hidden (invite-after-permission-check ctx) ctx))))

(t/deftest requested-admission-rechecks-owner-after-permission-check
  (let [{:keys [team requester] :as ctx} (setup-request)]
    (t/is (th/success? (request-access ctx {:team-id (:id team)})))
    (assert-hidden (invite-after-permission-check ctx) ctx)
    (t/is (some? (th/db-get :team-access-request {:team-id (:id team) :requester-id (:id requester)})))))

(t/deftest hidden-team-cannot-be-handed-to-new-owner
  (let [{:keys [owner team requester] :as ctx} (setup-request)]
    (mark-profile-root ctx)
    (with-redefs [cf/flags #{:admin-console}]
      (with-mocks [nitrate {:target 'app.nitrate/call :return nil}]
        (assert-hidden (th/try-on!
                        (db/tx-run! th/*system* teams/assign-team-owner (:id team) (:id requester)
                                    {:actor-id (:id owner) :prev-owner-id (:id owner)}))
                       ctx)
        (t/is (zero? (:call-count @nitrate)))))))

(t/deftest deleted-team-cannot-be-handed-to-existing-member
  (let [{:keys [owner team requester]} (setup-request)
        membership                     {:team-id (:id team) :profile-id (:id requester)}]
    (th/create-team-role* (assoc membership :role :editor))
    (th/db-update! :team {:deleted-at (ct/in-future "24h")} {:id (:id team)})
    (let [out (th/try-on!
               (db/tx-run! th/*system* teams/assign-team-owner (:id team) (:id requester)
                           {:actor-id (:id owner) :prev-owner-id (:id owner)}))]
      (t/is (= :object-not-found (-> out :error ex-data :code)))
      (t/is (false? (:is-owner (th/db-get :team-profile-rel membership)))))))

(defn- request-after-change
  ([ctx params change]
   (request-after-change ctx params change 1))
  ([ctx params change resolution-number]
   (let [resolved (promise)
         resume   (promise)
         original perms/resolve-team-id
         calls    (atom 0)]
     (with-redefs [perms/resolve-team-id
                   (fn [& args]
                     (let [result (apply original args)]
                       (when (= resolution-number (swap! calls inc))
                         (deliver resolved true)
                         (when (= ::timeout (deref resume 10000 ::timeout))
                           (throw (ex-info "Timed out waiting for change" {}))))
                       result))]
       (let [request (future (request-access ctx params))]
         (try
           (when (= ::timeout (deref resolved 10000 ::timeout))
             (throw (ex-info "Timed out waiting for resolution" {})))
           (change)
           (finally
             (deliver resume true)))
         (let [out (deref request 10000 ::timeout)]
           (when (= ::timeout out)
             (throw (ex-info "Timed out waiting for request" {})))
           out))))))

(defn- assert-no-request-or-email [ctx mock]
  (t/is (empty? (th/db-query :team-access-request {:requester-id (get-in ctx [:requester :id])})))
  (t/is (zero? (:call-count @mock))))

(t/deftest profile-deletion-commits-after-resolution
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)
          out (request-after-change ctx {:team-id (get-in ctx [:team :id])}
                                    #(mark-profile-root ctx))]
      (t/is (= :object-not-found (-> out :error ex-data :code)))
      (assert-no-request-or-email ctx mock))))

(t/deftest file-deletion-commits-after-resolution
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)
          out (request-after-change ctx {:file-id (get-in ctx [:file :id])}
                                    #(th/db-update! :file {:deleted-at (ct/in-future "24h")}
                                                    {:id (get-in ctx [:file :id])}))]
      (t/is (= :object-not-found (-> out :error ex-data :code)))
      (assert-no-request-or-email ctx mock))))

(t/deftest file-move-commits-after-resolution
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx     (setup-request)
          owner   (th/create-profile* 3)
          team    (th/create-team* 2 {:profile-id (:id owner)})
          project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})
          out     (request-after-change ctx {:file-id (get-in ctx [:file :id])}
                                        #(th/db-update! :file {:project-id (:id project)}
                                                        {:id (get-in ctx [:file :id])}))]
      (t/is (instance? java.sql.SQLTransientException (:error out)))
      (assert-no-request-or-email ctx mock))))

(t/deftest file-move-commits-after-team-resolution-with-both-ids
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx     (setup-request)
          owner   (th/create-profile* 3)
          team    (th/create-team* 2 {:profile-id (:id owner)})
          project (th/create-project* 2 {:profile-id (:id owner) :team-id (:id team)})
          out     (request-after-change ctx {:team-id (get-in ctx [:team :id])
                                             :file-id (get-in ctx [:file :id])}
                                        #(th/db-update! :file {:project-id (:id project)}
                                                        {:id (get-in ctx [:file :id])})
                                        2)]
      (t/is (instance? java.sql.SQLTransientException (:error out)))
      (assert-no-request-or-email ctx mock))))

(t/deftest membership-removal-commits-after-resolution
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx    (setup-request)
          member (th/create-profile* 3)]
      (th/create-team-role* {:team-id (get-in ctx [:team :id]) :profile-id (:id member) :role :viewer})
      (mark-profile-root ctx)
      (let [out (request-after-change ctx {:team-id (get-in ctx [:team :id])}
                                      #(db/delete! th/*pool* :team-profile-rel
                                                   {:team-id (get-in ctx [:team :id])
                                                    :profile-id (:id member)}))]
        (t/is (= :object-not-found (-> out :error ex-data :code)))
        (assert-no-request-or-email ctx mock)))))

(t/deftest concurrent-profile-deletion-is-retryable
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx     (setup-request)
          locked  (promise)
          release (promise)
          holder  (future
                    (db/tx-run! th/*system*
                                (fn [{:keys [::db/conn]}]
                                  (db/update! conn :profile {:deleted-at (ct/in-future "24h")}
                                              {:id (get-in ctx [:owner :id])})
                                  (deliver locked true)
                                  (when (= ::timeout (deref release 10000 ::timeout))
                                    (throw (ex-info "Timed out waiting for release" {}))))))]
      (try
        (t/is (= true (deref locked 10000 ::timeout)))
        (let [out (request-access ctx {:team-id (get-in ctx [:team :id])})]
          (t/is (instance? java.sql.SQLTransientException (:error out)))
          (assert-no-request-or-email ctx mock))
        (finally
          (deliver release true)
          (t/is (not= ::timeout (deref holder 10000 ::timeout)))))
      (assert-rejected ctx {:team-id (get-in ctx [:team :id])} mock))))

(t/deftest request-holds-visibility-locks-through-write
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx      (setup-request)
          locked   (promise)
          release  (promise)
          original lifecycle/lock-live-file-path]
      (with-redefs [lifecycle/lock-live-file-path
                    (fn [& args]
                      (let [path (apply original args)]
                        (deliver locked true)
                        (when (= ::timeout (deref release 10000 ::timeout))
                          (throw (ex-info "Timed out waiting for release" {})))
                        path))]
        (let [request (future (request-access ctx {:file-id (get-in ctx [:file :id])}))]
          (try
            (t/is (= true (deref locked 10000 ::timeout)))
            (doseq [[sql id] [["SELECT id FROM team WHERE id = ? FOR UPDATE NOWAIT" (get-in ctx [:team :id])]
                              ["SELECT id FROM project WHERE id = ? FOR UPDATE NOWAIT" (get-in ctx [:project :id])]
                              ["SELECT id FROM file WHERE id = ? FOR UPDATE NOWAIT" (get-in ctx [:file :id])]
                              ["SELECT id FROM profile WHERE id = ? FOR UPDATE NOWAIT" (get-in ctx [:owner :id])]]]
              (t/is (thrown? java.sql.SQLTransientException
                             (db/tx-run! th/*system*
                                         (fn [{:keys [::db/conn]}]
                                           (lifecycle/lock-rows db/exec-one! conn [sql id]))))))
            (t/is (thrown? java.sql.SQLTransientException
                           (db/tx-run! th/*system*
                                       (fn [{:keys [::db/conn]}]
                                         (lifecycle/lock-rows db/exec-one! conn
                                                              ["SELECT team_id FROM team_profile_rel
                                                                 WHERE team_id = ? AND profile_id = ?
                                                                 FOR UPDATE NOWAIT"
                                                               (get-in ctx [:team :id])
                                                               (get-in ctx [:owner :id])])))))
            (finally
              (deliver release true)))
          (let [out (deref request 10000 ::timeout)]
            (t/is (not= ::timeout out))
            (t/is (th/success? out))
            (t/is (= 1 (:call-count @mock)))))))))

(t/deftest live-team-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)]
      (t/is (th/success? (request-access ctx {:team-id (get-in ctx [:team :id])})))
      (t/is (= 1 (:call-count @mock))))))

(t/deftest live-file-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)]
      (t/is (th/success? (request-access ctx {:file-id (get-in ctx [:file :id])})))
      (t/is (= 1 (:call-count @mock))))))

(t/deftest matching-team-and-file-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)]
      (t/is (th/success? (request-access ctx {:team-id (get-in ctx [:team :id])
                                              :file-id (get-in ctx [:file :id])})))
      (t/is (= 1 (:call-count @mock))))))

(t/deftest mismatched-team-and-file-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx   (setup-request)
          owner (th/create-profile* 3)
          team  (th/create-team* 2 {:profile-id (:id owner)})]
      (assert-rejected ctx {:team-id (:id team)
                            :file-id (get-in ctx [:file :id])} mock))))

(t/deftest hidden-profile-team-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)]
      (mark-profile-root ctx)
      (assert-rejected ctx {:team-id (get-in ctx [:team :id])} mock)
      (assert-rejected ctx {:file-id (get-in ctx [:file :id])} mock))))

(t/deftest shared-team-remains-visible
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx    (setup-request)
          member (th/create-profile* 3)]
      (th/create-team-role* {:team-id (get-in ctx [:team :id]) :profile-id (:id member) :role :viewer})
      (mark-profile-root ctx)
      (t/is (th/success? (request-access ctx {:team-id (get-in ctx [:team :id])})))
      (t/is (= 1 (:call-count @mock))))))

(t/deftest deleted-team-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)]
      (th/db-update! :team {:deleted-at (ct/in-future "24h")} {:id (get-in ctx [:team :id])})
      (assert-rejected ctx {:team-id (get-in ctx [:team :id])} mock)
      (assert-rejected ctx {:file-id (get-in ctx [:file :id])} mock))))

(t/deftest deleted-project-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)]
      (th/db-update! :project {:deleted-at (ct/in-future "24h")} {:id (get-in ctx [:project :id])})
      (assert-rejected ctx {:file-id (get-in ctx [:file :id])} mock)
      (assert-rejected ctx {:team-id (get-in ctx [:team :id]) :file-id (get-in ctx [:file :id])} mock))))

(t/deftest deleted-file-request
  (with-mocks [mock {:target 'app.email/send-template :return nil}]
    (let [ctx (setup-request)]
      (th/db-update! :file {:deleted-at (ct/in-future "24h")} {:id (get-in ctx [:file :id])})
      (assert-rejected ctx {:file-id (get-in ctx [:file :id])} mock))))
