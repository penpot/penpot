;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-read-only-owner-test
  "A read-only owner (`is_owner` without `is_admin` nor `can_edit`) owns
  the Personal Projects team of an organization Viewer: viewer rules,
  except that projects and files can still be deleted."
  (:require
   [app.binfile.common :as bfc]
   [app.common.time :as ct]
   [app.common.types.team :as ctt]
   [app.db :as db]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.projects :as projects]
   [app.rpc.commands.teams :as teams]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(def ^:private read-only-owner-permissions
  {:is-owner true :is-admin false :can-edit false})

(defn- create-read-only-owner-team
  "A team owned by a new profile, with a project and a file, whose owner
  row is then turned into a read-only owner one."
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})
        project (th/create-project* 1 {:profile-id (:id profile)
                                       :team-id (:id team)})
        file    (th/create-file* 1 {:profile-id (:id profile)
                                    :project-id (:id project)})]
    (th/db-update! :team-profile-rel
                   ctt/read-only-owner-flags
                   {:team-id (:id team) :profile-id (:id profile)})
    {:profile profile :team team :project project :file file}))

(defn- refused?
  "Runs the command and tells whether it was refused: permission checks
  answer not found, team management a validation error. Takes the params,
  not the result, so a failure report stays small."
  [params]
  (let [out (th/command! params)]
    (contains? #{:not-found :validation} (some-> (:error out) (th/ex-type)))))

;; --- Permission derivation

(t/deftest read-only-owner-permissions-are-derived-in-every-lookup
  (let [{:keys [profile team project file]} (create-read-only-owner-team)
        profile-id (:id profile)]
    (t/is (= (assoc read-only-owner-permissions :can-read true)
             (teams/get-permissions th/*pool* profile-id (:id team))))
    (t/is (= (assoc read-only-owner-permissions :can-read true)
             (#'projects/get-permissions th/*pool* profile-id (:id project))))
    (t/is (= (assoc read-only-owner-permissions
                    :type :membership
                    :can-read true
                    :is-logged true)
             (bfc/get-file-permissions th/*pool* profile-id (:id file))))

    (let [out  (th/command! {::th/type :get-teams
                             ::rpc/profile-id profile-id})
          team (->> (:result out)
                    (filter #(= (:id team) (:id %)))
                    (first))]
      (t/is (th/success? out))
      (t/is (= (assoc read-only-owner-permissions :type :membership)
               (:permissions team))))))

(t/deftest other-membership-flags-keep-their-derived-permissions
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})]
    (doseq [[row expected]
            [[{:is-owner true :is-admin true :can-edit true}
              {:is-owner true :is-admin true :can-edit true}]
             [{:is-owner true :is-admin false :can-edit true}
              {:is-owner true :is-admin true :can-edit true}]
             [{:is-owner true :is-admin true :can-edit false}
              {:is-owner true :is-admin true :can-edit true}]
             [{:is-owner false :is-admin true :can-edit false}
              {:is-owner false :is-admin true :can-edit true}]
             [{:is-owner false :is-admin false :can-edit true}
              {:is-owner false :is-admin false :can-edit true}]
             [{:is-owner false :is-admin false :can-edit false}
              {:is-owner false :is-admin false :can-edit false}]]]
      (th/db-update! :team-profile-rel row {:team-id (:id team) :profile-id (:id profile)})
      (t/is (= (assoc expected :can-read true)
               (teams/get-permissions th/*pool* (:id profile) (:id team)))
            (str "membership row " row)))))

;; --- Delete carve-out

(t/deftest read-only-owner-can-delete-projects
  (let [{:keys [profile project]} (create-read-only-owner-team)
        out (th/command! {::th/type :delete-project
                          ::rpc/profile-id (:id profile)
                          :id (:id project)})]
    (t/is (th/success? out))
    (t/is (some? (:deleted-at (th/db-get :project {:id (:id project)}
                                         {::db/remove-deleted false}))))))

(t/deftest read-only-owner-can-delete-files
  (let [{:keys [profile file]} (create-read-only-owner-team)
        out (th/command! {::th/type :delete-file
                          ::rpc/profile-id (:id profile)
                          :id (:id file)})]
    (t/is (th/success? out))
    (t/is (some? (:deleted-at (th/db-get :file {:id (:id file)}
                                         {::db/remove-deleted false}))))))

(t/deftest read-only-owner-can-permanently-delete-files
  (let [{:keys [profile team file]} (create-read-only-owner-team)
        _       (th/mark-file-deleted* {:id (:id file)})
        trashed (:deleted-at (th/db-get :file {:id (:id file)} {::db/remove-deleted false}))
        out     (th/command! {::th/type :permanently-delete-team-files
                              ::rpc/profile-id (:id profile)
                              :team-id (:id team)
                              :ids #{(:id file)}})]
    (t/is (th/success? out))
    (t/is (= [:progress :end] (mapv first (th/consume-sse (:result out)))))
    ;; The deletion mark moves from the end of the trash delay to now.
    (t/is (not= trashed (:deleted-at (th/db-get :file {:id (:id file)}
                                                {::db/remove-deleted false}))))))

(t/deftest read-only-owner-can-permanently-delete-a-trashed-project
  (let [{:keys [profile team project file]} (create-read-only-owner-team)
        now     (ct/inst "2025-10-31T00:00:00Z")
        trashed (ct/inst "2025-11-07T00:00:00Z")]
    (th/db-update! :project {:deleted-at trashed} {:id (:id project)})
    (th/db-update! :file {:deleted-at trashed} {:id (:id file)})
    (binding [ct/*clock* (ct/fixed-clock now)]
      (let [out (th/command! {::th/type :permanently-delete-team-files
                              ::rpc/profile-id (:id profile)
                              :team-id (:id team)
                              :ids #{(:id file)}
                              :project-ids #{(:id project)}})]
        (t/is (th/success? out))
        (th/consume-sse (:result out))))
    (t/is (= now (:deleted-at (th/db-get :project {:id (:id project)}
                                         {::db/remove-deleted false}))))
    (t/is (= now (:deleted-at (th/db-get :file {:id (:id file)}
                                         {::db/remove-deleted false}))))))

(t/deftest viewer-cannot-delete-projects-or-files
  (let [owner   (th/create-profile* 1 {:is-active true})
        viewer  (th/create-profile* 2 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id owner)})
        project (th/create-project* 1 {:profile-id (:id owner) :team-id (:id team)})
        file    (th/create-file* 1 {:profile-id (:id owner) :project-id (:id project)})
        _       (th/create-team-role* {:team-id (:id team)
                                       :profile-id (:id viewer)
                                       :role :viewer})]
    (t/is (refused? {::th/type :delete-file
                     ::rpc/profile-id (:id viewer)
                     :id (:id file)}))
    (t/is (refused? {::th/type :delete-project
                     ::rpc/profile-id (:id viewer)
                     :id (:id project)}))
    (t/is (refused? {::th/type :permanently-delete-team-files
                     ::rpc/profile-id (:id viewer)
                     :team-id (:id team)
                     :ids #{(:id file)}}))))

;; --- Everything else stays viewer only

(t/deftest read-only-owner-cannot-create-or-edit
  (let [{:keys [profile team project file]} (create-read-only-owner-team)
        profile-id (:id profile)]
    (t/is (refused? {::th/type :create-project
                     ::rpc/profile-id profile-id
                     :team-id (:id team)
                     :name "new project"}))
    (t/is (refused? {::th/type :rename-project
                     ::rpc/profile-id profile-id
                     :id (:id project)
                     :name "renamed"}))
    (t/is (refused? {::th/type :create-file
                     ::rpc/profile-id profile-id
                     :project-id (:id project)
                     :name "new file"}))
    (t/is (refused? {::th/type :rename-file
                     ::rpc/profile-id profile-id
                     :id (:id file)
                     :name "renamed"}))
    (let [out (th/command! {::th/type :get-all-projects
                            ::rpc/profile-id profile-id})]
      (t/is (th/success? out))
      (t/is (not-any? #(= (:id team) (:team-id %)) (:result out))))))

(t/deftest read-only-owner-cannot-restore-deleted-files
  (let [{:keys [profile team file]} (create-read-only-owner-team)
        _   (th/mark-file-deleted* {:id (:id file)})
        out (th/command! {::th/type :restore-deleted-team-files
                          ::rpc/profile-id (:id profile)
                          :team-id (:id team)
                          :ids #{(:id file)}})]
    ;; The command streams its outcome, so the refusal is an event of the
    ;; stream and the file stays deleted.
    (t/is (= [:error] (mapv first (th/consume-sse (:result out)))))
    (t/is (some? (:deleted-at (th/db-get :file {:id (:id file)}
                                         {::db/remove-deleted false}))))))

(t/deftest read-only-owner-cannot-manage-the-team
  (let [{:keys [profile team]} (create-read-only-owner-team)
        member     (th/create-profile* 2 {:is-active true})
        _          (th/create-team-role* {:team-id (:id team)
                                          :profile-id (:id member)
                                          :role :editor})
        profile-id (:id profile)]
    (t/is (refused? {::th/type :update-team-member-role
                     ::rpc/profile-id profile-id
                     :team-id (:id team)
                     :member-id (:id member)
                     :role :owner}))
    (t/is (refused? {::th/type :delete-team-member
                     ::rpc/profile-id profile-id
                     :team-id (:id team)
                     :member-id (:id member)}))
    (t/is (refused? {::th/type :create-team-invitations
                     ::rpc/profile-id profile-id
                     :team-id (:id team)
                     :role :editor
                     :emails ["someone@example.com"]}))
    ;; Leaving needs handing the team over, which a read-only owner
    ;; cannot do.
    (t/is (refused? {::th/type :leave-team
                     ::rpc/profile-id profile-id
                     :id (:id team)
                     :reassign-to (:id member)}))
    (t/is (= {:is-owner true :is-admin false :can-edit false}
             (select-keys (th/db-get :team-profile-rel {:team-id (:id team) :profile-id profile-id})
                          [:is-owner :is-admin :can-edit])))
    (t/is (= {:is-owner false :is-admin false :can-edit true}
             (select-keys (th/db-get :team-profile-rel {:team-id (:id team) :profile-id (:id member)})
                          [:is-owner :is-admin :can-edit])))))

(t/deftest read-only-owner-cannot-delete-the-team
  (let [{:keys [profile team]} (create-read-only-owner-team)
        out (th/command! {::th/type :delete-team
                          ::rpc/profile-id (:id profile)
                          :id (:id team)})]
    (t/is (not (th/success? out)))
    (t/is (= :only-owner-can-delete-team (th/ex-code (:error out))))
    (t/is (nil? (:deleted-at (th/db-get :team {:id (:id team)}
                                        {::db/remove-deleted false}))))))
