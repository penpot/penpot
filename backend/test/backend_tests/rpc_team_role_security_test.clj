;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-team-role-security-test
  (:require
   [app.common.time :as ct]
   [app.config :as cf]
   [app.db :as db]
   [app.msgbus :as mbus]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.profile :as profile]
   [app.rpc.commands.teams :as teams]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(t/deftest demoted-file-creator-keeps-read-but-loses-edit
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]

    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [project (th/create-project* 1 {:profile-id (:id owner)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id editor)
                                      :project-id (:id project)})]

      (t/testing "the creator can rename the file before demotion"
        (let [out (th/command! {::th/type :rename-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :name "renamed"})]
          (t/is (th/success? out))))

      (t/testing "demote the creator to viewer"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :viewer})]
          (t/is (th/success? out))))

      (t/testing "the demoted creator keeps read access with viewer permissions"
        (let [out (th/command! {::th/type :get-file-summary
                                ::rpc/profile-id (:id editor)
                                :id (:id file)})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :get-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :components-v2 true})]
          (t/is (th/success? out))
          (t/is (= {:is-owner false
                    :is-admin false
                    :can-edit false
                    :can-read true}
                   (select-keys (get-in out [:result :permissions])
                                [:is-owner :is-admin :can-edit :can-read])))))

      (t/testing "the demoted creator cannot edit or delete the file"
        (let [out   (th/command! {::th/type :rename-file
                                  ::rpc/profile-id (:id editor)
                                  :id (:id file)
                                  :name "renamed-again"})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found)))
        (let [out   (th/command! {::th/type :delete-file
                                  ::rpc/profile-id (:id editor)
                                  :id (:id file)})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found))))

      (t/testing "the creator row keeps its owner flags after demotion"
        (let [rows (th/db-query :file-profile-rel
                                {:file-id (:id file)
                                 :profile-id (:id editor)})
              row  (first rows)]
          (t/is (= 1 (count rows)))
          (t/is (true? (:is-owner row)))
          (t/is (true? (:is-admin row)))
          (t/is (true? (:can-edit row)))))

      (t/testing "promoting the member back to editor restores the edit"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :editor})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :rename-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :name "renamed-again"})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :get-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :components-v2 true})]
          (t/is (th/success? out))
          (t/is (= {:is-owner true
                    :is-admin true
                    :can-edit true}
                   (select-keys (get-in out [:result :permissions])
                                [:is-owner :is-admin :can-edit]))))))))

(t/deftest demoted-project-creator-cannot-edit-project-or-project-files
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]

    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id owner)
                                      :project-id (:id project)})]

      (t/testing "the creator can rename the project and the file before demotion"
        (let [out (th/command! {::th/type :rename-project
                                ::rpc/profile-id (:id editor)
                                :id (:id project)
                                :name "renamed-project"})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :rename-file
                                ::rpc/profile-id (:id editor)
                                :id (:id file)
                                :name "renamed-file"})]
          (t/is (th/success? out))))

      (t/testing "demote the creator to viewer"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :viewer})]
          (t/is (th/success? out))))

      (t/testing "the demoted creator keeps read access"
        (let [out (th/command! {::th/type :get-project
                                ::rpc/profile-id (:id editor)
                                :id (:id project)})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :get-file-summary
                                ::rpc/profile-id (:id editor)
                                :id (:id file)})]
          (t/is (th/success? out))))

      (t/testing "the demoted creator cannot edit or delete the project"
        (let [out   (th/command! {::th/type :rename-project
                                  ::rpc/profile-id (:id editor)
                                  :id (:id project)
                                  :name "renamed-again"})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found)))
        (let [out   (th/command! {::th/type :delete-project
                                  ::rpc/profile-id (:id editor)
                                  :id (:id project)})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found))))

      (t/testing "the demoted creator cannot edit files or create files in the project"
        (let [out   (th/command! {::th/type :rename-file
                                  ::rpc/profile-id (:id editor)
                                  :id (:id file)
                                  :name "renamed-file-again"})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found)))
        (let [out   (th/command! {::th/type :create-file
                                  ::rpc/profile-id (:id editor)
                                  :project-id (:id project)
                                  :name "new-file"
                                  :is-shared false})
              error (:error out)]
          (t/is (th/ex-info? error))
          (t/is (th/ex-of-type? error :not-found))))

      (t/testing "the creator row keeps its owner flags after demotion"
        (let [rows (th/db-query :project-profile-rel
                                {:project-id (:id project)
                                 :profile-id (:id editor)})
              row  (first rows)]
          (t/is (= 1 (count rows)))
          (t/is (true? (:is-owner row)))
          (t/is (true? (:is-admin row)))
          (t/is (true? (:can-edit row)))))

      (t/testing "promoting the member back to editor restores the edit"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :editor})]
          (t/is (th/success? out)))
        (let [out (th/command! {::th/type :rename-project
                                ::rpc/profile-id (:id editor)
                                :id (:id project)
                                :name "renamed-again"})]
          (t/is (th/success? out)))))))

(t/deftest demotion-removes-created-project-from-editable-lists
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]

    (th/create-team-role* {:team-id (:id team)
                           :profile-id (:id editor)
                           :role :editor})

    (let [project (th/create-project* 1 {:profile-id (:id editor)
                                         :team-id (:id team)})
          file    (th/create-file* 1 {:profile-id (:id owner)
                                      :project-id (:id project)
                                      :name "demotion-searchable-file"})]

      (t/testing "before demotion the project and file are listed as editable"
        (let [out (th/command! {::th/type :get-all-projects
                                ::rpc/profile-id (:id editor)})]
          (t/is (th/success? out))
          (t/is (some #(= (:id project) (:id %)) (:result out))))
        (let [out (th/command! {::th/type :search-files
                                ::rpc/profile-id (:id editor)
                                :team-id (:id team)
                                :search-term "demotion-searchable"})]
          (t/is (th/success? out))
          (t/is (some #(= (:id file) (:id %)) (:result out)))))

      (t/testing "demote the creator to viewer"
        (let [out (th/command! {::th/type :update-team-member-role
                                ::rpc/profile-id (:id owner)
                                :team-id (:id team)
                                :member-id (:id editor)
                                :role :viewer})]
          (t/is (th/success? out))))

      (t/testing "the project and file disappear from editable lists"
        (let [out (th/command! {::th/type :get-all-projects
                                ::rpc/profile-id (:id editor)})]
          (t/is (th/success? out))
          (t/is (not-any? #(= (:id project) (:id %)) (:result out))))
        (let [out (th/command! {::th/type :search-files
                                ::rpc/profile-id (:id editor)
                                :team-id (:id team)
                                :search-term "demotion-searchable"})]
          (t/is (th/success? out))
          (t/is (empty? (:result out))))))))

(defn- create-shared-team
  []
  (let [a    (:id (th/create-profile* 1 {:is-active true}))
        b    (:id (th/create-profile* 2 {:is-active true}))
        c    (:id (th/create-profile* 3 {:is-active true}))
        team (:id (th/create-team* 1 {:profile-id a}))]
    (th/create-team-role* {:team-id team :profile-id b :role :editor})
    (th/create-team-role* {:team-id team :profile-id c :role :admin})
    {:a a :b b :c c :team team}))

(defn- transfer [{:keys [a b team]}]
  (th/command! {::th/type :update-team-member-role ::rpc/profile-id a
                :team-id team :member-id b :role :owner}))

(defn- leave [{:keys [a b team]}]
  (th/command! {::th/type :leave-team ::rpc/profile-id a :id team :reassign-to b}))

(defn- delete-account [id]
  (th/command! {::th/type :delete-profile ::rpc/profile-id id}))

(defn- get-roles [team]
  (into #{} (map #(select-keys % [:profile-id :is-owner :is-admin :can-edit]))
        (th/db-query :team-profile-rel {:team-id team})))

(defn- check-marked-successor [request expired?]
  (with-redefs [cf/flags (disj cf/flags :admin-console)]
    (let [{:keys [b c team] :as ctx} (create-shared-team)
          before                     (get-roles team)
          events                     (atom [])]
      (t/is (th/success? (delete-account b)))
      (when expired?
        (th/db-update! :profile {:deleted-at (ct/in-past "1h")} {:id b}))
      (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj (:type message)))]
        (t/is (th/ex-of-code? (:error (request ctx)) :member-does-not-exist))
        (t/is (= before (get-roles team)))
        (t/is (empty? @events))
        (t/is (th/success? (request (assoc ctx :b c))))
        (t/is (:is-owner (th/db-get :team-profile-rel {:team-id team :profile-id c})))
        (t/is (= 1 (count (filter #{:team-role-change} @events))))))))

(t/deftest transfer-rejects-pending-deletion
  (check-marked-successor transfer false))

(t/deftest transfer-rejects-expired-profile
  (check-marked-successor transfer true))

(t/deftest leave-rejects-pending-deletion
  (check-marked-successor leave false))

(t/deftest leave-rejects-expired-profile
  (check-marked-successor leave true))

(t/deftest delete-profile-lock-prevents-transfer
  (let [{:keys [b team] :as ctx} (create-shared-team)
        before                   (get-roles team)
        get-owned                profile/get-owned-teams
        attempt                  (promise)]
    (with-redefs [cf/flags (disj cf/flags :admin-console)
                  profile/get-owned-teams
                  (fn [conn id]
                    ;; The RPC already holds the profile lock on its own connection.
                    (deliver attempt (transfer ctx))
                    (get-owned conn id))]
      (t/is (th/success? (delete-account b)))
      (t/is (instance? java.sql.SQLTransientException (:error (deref attempt 1000 nil))))
      (t/is (th/ex-of-code? (:error (transfer ctx)) :member-does-not-exist))
      (t/is (= before (get-roles team))))))

(def ^:private sql:waiting-for-transfer
  "Observe the deletion waiting on this transaction before releasing the successor."
  "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted
                     AND pg_backend_pid() = ANY(pg_blocking_pids(pid))) AS blocked")

(t/deftest transfer-lock-precedes-delete-profile-ownership-check
  (let [{:keys [a b team]} (create-shared-team)]
    (with-redefs [cf/flags (disj cf/flags :admin-console)]
      (let [deletion (db/tx-run! th/*system*
                                 (fn [cfg]
                                   (teams/update-team-member-role cfg {:profile-id a :team-id team
                                                                       :member-id b :role :owner})
                                   (let [result (future (delete-account b))
                                         end    (+ (System/nanoTime) 5000000000)]
                                     (t/is (loop []
                                             (cond
                                               (:blocked (db/exec-one! cfg [sql:waiting-for-transfer])) true
                                               (or (realized? result) (> (System/nanoTime) end)) false
                                               :else (recur))))
                                     result)))]
        (t/is (th/ex-of-code? (:error (deref deletion 10000 nil)) :owner-teams-with-people))
        (t/is (:is-owner (th/db-get :team-profile-rel {:team-id team :profile-id b})))
        (t/is (nil? (:deleted-at (th/db-get :profile {:id b} {::db/remove-deleted false}))))))))

(t/deftest failed-organization-successor-rolls-back-previous-handoff
  (let [{:keys [a b c team]} (create-shared-team)
        other                (:id (th/create-team* 2 {:profile-id a}))
        before               (get-roles team)
        events               (atom [])]
    (th/create-team-role* {:team-id other :profile-id b :role :editor})
    (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id b})
    (with-redefs [mbus/pub! (fn [_ & {:keys [message]}] (swap! events conj (:type message)))]
      (let [out (th/try-on!
                 (db/tx-run! th/*system*
                             (fn [cfg]
                               (teams/leave-team cfg {:profile-id a :id team :reassign-to c})
                               (teams/leave-team cfg {:profile-id a :id other :reassign-to b}))))]
        (t/is (th/ex-of-code? (:error out) :member-does-not-exist))
        (t/is (= before (get-roles team)))
        (t/is (:is-owner (th/db-get :team-profile-rel {:team-id other :profile-id a})))
        (t/is (empty? @events))))))

(t/deftest ordinary-role-change-does-not-lock-the-successor-profile
  (let [{:keys [a b team]} (create-shared-team)]
    (db/tx-run! th/*system*
                (fn [cfg]
                  (db/get cfg :profile {:id b} {::db/for-update true})
                  (t/is (th/success? (th/command! {::th/type :update-team-member-role
                                                   ::rpc/profile-id a :team-id team
                                                   :member-id b :role :admin})))))
    (t/is (:is-admin (th/db-get :team-profile-rel {:team-id team :profile-id b})))))
