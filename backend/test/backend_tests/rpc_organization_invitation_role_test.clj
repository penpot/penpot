;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-organization-invitation-role-test
  "A pending invitation to an organization carries the org role, Editor
  or Viewer, the person joins the organization with."
  (:require
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.tokens :as tokens]
   [backend-tests.helpers :as th]
   [clojure.test :as t]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once (t/compose-fixtures
                       (partial th/init-config [:enable-admin-console])
                       th/init-system))
(t/use-fixtures :each th/database-reset)

(defn- create-team
  "A team of `owner`, created while Nitrate knows nothing of it."
  [n owner]
  (with-redefs [nitrate/call (constantly nil)]
    (th/create-team* n {:profile-id (:id owner)})))

(defn- setup
  "An organization owned by `owner` with one team, and a person to
  invite (`invitee`) who already has a Penpot account."
  []
  (let [[owner invitee]
        (with-redefs [nitrate/call (constantly nil)]
          [(th/create-profile* 1 {:is-active true :fullname "Olivia Ramos"})
           (th/create-profile* 2 {:is-active true :fullname "Carol"})])
        team    (create-team 1 owner)
        org-id  (uuid/random)]
    {:owner owner
     :invitee invitee
     :team team
     :organization {:id org-id
                    :name "Moringa"
                    :slug "moringa"
                    :owner-id (:id owner)
                    :avatar-bg-url nil
                    :permissions {:send-invitations "ownersAndAdmins"
                                  :new-team-members "anyone"}}}))

(defn- nitrate-call
  "Nitrate for `organization` and its `teams`, the team of the state by
  default, where `invitee` is not a member yet. Records in `added` the
  params of each person it adds."
  ([state added]
   (nitrate-call state added [(:team state)]))
  ([{:keys [organization]} added teams]
   (let [team-ids (into #{} (map :id) teams)]
     (fn [_cfg method params]
       (case method
         :get-organization-summary
         {:id (:id organization)
          :name (:name organization)
          :owner-id (:owner-id organization)
          :avatar-bg-url (:avatar-bg-url organization)
          :teams (mapv (fn [{:keys [id]}] {:id id :is-your-penpot false}) teams)}

         :get-team-organization
         (if (contains? team-ids (:team-id params))
           {:organization organization :is-your-penpot false}
           {:organization nil :is-your-penpot false})

         :get-organization-membership
         {:is-member false :organization-id (:id organization)}

         ;; The default team created on joining is in no organization yet
         :get-organization-membership-by-team
         (if (contains? team-ids (:team-id params))
           {:is-member false :organization-id (:id organization)}
           {:is-member false})

         :add-profile-to-organization
         (do (swap! added conj params)
             {:is-member true :organization-id (:id organization)})

         :set-team-organization {:id (:team-id params)}
         :get-team-organization-viewers []
         :get-organization-members []
         nil)))))

(defn- insert-organization-invitation
  [organization-id email role]
  (th/db-insert! :team-invitation
                 {:id (uuid/random)
                  :org-id organization-id
                  :email-to email
                  :role role
                  :valid-until (ct/in-future "876000h")}))

(defn- insert-team-invitation
  [team-id email role]
  (th/db-insert! :team-invitation
                 {:id (uuid/random)
                  :team-id team-id
                  :email-to email
                  :role role
                  :valid-until (ct/in-future "48h")}))

(defn- get-organization-invitation
  [organization-id email]
  (db/get* th/*pool* :team-invitation {:org-id organization-id :email-to email}))

(defn- get-team-invitation
  [team-id email]
  (db/get* th/*pool* :team-invitation {:team-id team-id :email-to email}))

(defn- get-org-roles
  "The org role of each pending invitation, by email, as Nitrate reads it."
  [{:keys [owner organization]}]
  (->> (th/management-command! {::th/type :get-organization-invitations
                                ::rpc/profile-id (:id owner)
                                :organization-id (:id organization)})
       :result
       (into {} (map (juxt :email :org-role)))))

(defn- invite-to-organization
  [{:keys [owner organization]} email role]
  (th/management-command! (cond-> {::th/type :invite-to-organization
                                   ::rpc/profile-id (:id owner)
                                   :email email
                                   :organization {:id (:id organization)
                                                  :name (:name organization)
                                                  :initials "MO"
                                                  :logo nil
                                                  :avatar-bg-url nil}}
                            (some? role) (assoc :role role))))

(defn- change-org-role
  [{:keys [owner organization]} email role]
  (th/management-command! {::th/type :update-organization-invitation-role
                           ::rpc/profile-id (:id owner)
                           :organization-id (:id organization)
                           :email email
                           :role role}))

(t/deftest invitation-to-the-organization-carries-its-org-role
  (with-mocks [email-mock {:target 'app.email/send-template :return nil}]
    (let [{:keys [organization team] :as state} (setup)
          org-id (:id organization)]
      (insert-team-invitation (:id team) "carol@example.com" "editor")
      (with-redefs [cf/flags     (conj cf/flags :admin-console :email-verification)
                    nitrate/call (nitrate-call state (atom []))]

        (t/testing "Editor when Nitrate sends no org role"
          (t/is (th/success? (invite-to-organization state "dan@example.com" nil)))
          (t/is (= "editor" (:role (get-organization-invitation org-id "dan@example.com"))))
          (t/is (false? (:invited-as-viewer (second (:call-args @email-mock))))))

        (t/testing "Viewer, told in the email"
          (t/is (th/success? (invite-to-organization state "carol@example.com" :viewer)))
          (t/is (= "viewer" (:role (get-organization-invitation org-id "carol@example.com"))))
          (t/is (true? (:invited-as-viewer (second (:call-args @email-mock))))))

        (t/testing "the team invitations of a Viewer become viewer invitations"
          (t/is (= "viewer" (:role (get-team-invitation (:id team) "carol@example.com")))))

        (t/testing "each pending invitation shows its org role"
          (t/is (= {"carol@example.com" :viewer "dan@example.com" :editor}
                   (get-org-roles state))))))))

(t/deftest team-invitations-imply-an-org-role
  (let [{:keys [team] :as state} (setup)
        team-2 (create-team 2 (:owner state))]
    (insert-team-invitation (:id team) "viewer@example.com" "viewer")
    (insert-team-invitation (:id team) "admin@example.com" "admin")
    (insert-team-invitation (:id team-2) "viewers@example.com" "viewer")
    (insert-team-invitation (:id team) "viewers@example.com" "viewer")
    (insert-team-invitation (:id team-2) "both@example.com" "editor")
    (insert-team-invitation (:id team) "both@example.com" "viewer")
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call state (atom []) [team team-2])]
      (t/is (= {"viewer@example.com" :viewer
                "admin@example.com" :editor
                "viewers@example.com" :viewer
                "both@example.com" :editor}
               (get-org-roles state))))))

(defn- org-role-changes
  "The `update-organization-invitation-role` events submitted, by their props."
  [audit-mock]
  (->> (:call-args-list @audit-mock)
       (map second)
       (filter #(= "update-organization-invitation-role" (:name %)))
       (mapv :props)))

(t/deftest sending-an-invitation-again-with-another-org-role-changes-it
  (with-mocks [_email-mock {:target 'app.email/send-template :return nil}
               audit-mock  {:target 'app.loggers.audit/submit :return nil}]
    (let [{:keys [organization] :as state} (setup)
          org-id (:id organization)]
      (with-redefs [cf/flags     (conj cf/flags :admin-console :email-verification)
                    nitrate/call (nitrate-call state (atom []))]
        (t/is (th/success? (invite-to-organization state "carol@example.com" :viewer)))

        (t/testing "a first invitation records no change"
          (t/is (= [] (org-role-changes audit-mock))))

        (t/testing "the same org role again records no change"
          (t/is (th/success? (invite-to-organization state "carol@example.com" :viewer)))
          (t/is (= [] (org-role-changes audit-mock))))

        (t/testing "another org role replaces it, recorded from what to what"
          (t/is (th/success? (invite-to-organization state "carol@example.com" :editor)))
          (t/is (= "editor" (:role (get-organization-invitation org-id "carol@example.com"))))
          (t/is (= [{:organization-id org-id
                     :email "carol@example.com"
                     :previous-value :viewer
                     :new-value :editor}]
                   (org-role-changes audit-mock))))))))

(t/deftest org-owner-changes-the-org-role-of-a-pending-invitation
  (with-mocks [email-mock {:target 'app.email/send-template :return nil}
               audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (let [{:keys [organization team] :as state} (setup)
          org-id (:id organization)]
      (insert-organization-invitation org-id "carol@example.com" "editor")
      (insert-team-invitation (:id team) "carol@example.com" "admin")
      (insert-team-invitation (:id team) "erik@example.com" "viewer")
      (with-redefs [cf/flags     (conj cf/flags :admin-console)
                    nitrate/call (nitrate-call state (atom []))]

        (t/testing "an invitation to the organization becomes a Viewer one"
          (let [out (change-org-role state "carol@example.com" :viewer)]
            (t/is (th/success? out))
            (t/is (= {:previous-role :editor} (:result out)))
            (t/is (= "viewer" (:role (get-organization-invitation org-id "carol@example.com"))))
            (t/is (= "viewer" (:role (get-team-invitation (:id team) "carol@example.com"))))))

        (t/testing "the change is recorded, from what to what"
          (let [events (->> (:call-args-list @audit-mock)
                            (map second)
                            (filter #(= "update-organization-invitation-role" (:name %))))]
            (t/is (= 1 (count events)))
            (t/is (= {:organization-id org-id
                      :email "carol@example.com"
                      :previous-value :editor
                      :new-value :viewer}
                     (:props (first events))))))

        (t/testing "an invitation only to a team keeps the org role apart"
          (t/is (th/success? (change-org-role state "erik@example.com" :editor)))
          (t/is (= "viewer" (:role (get-team-invitation (:id team) "erik@example.com"))))
          (t/is (= "editor" (:org-role (get-team-invitation (:id team) "erik@example.com"))))
          (t/is (= :editor (get (get-org-roles state) "erik@example.com"))))

        (t/testing "Viewer to Editor lifts the limit and gives no editing"
          (t/is (th/success? (change-org-role state "carol@example.com" :editor)))
          (t/is (= "viewer" (:role (get-team-invitation (:id team) "carol@example.com")))))

        (t/testing "no email is sent"
          (t/is (not (:called? @email-mock))))

        (t/testing "an email without pending invitations"
          (let [out (change-org-role state "nobody@example.com" :viewer)]
            (t/is (= :object-not-found (th/ex-code (:error out))))))

        (t/testing "only the Org Owner"
          (let [out (th/management-command! {::th/type :update-organization-invitation-role
                                             ::rpc/profile-id (get-in state [:invitee :id])
                                             :organization-id org-id
                                             :email "erik@example.com"
                                             :role :viewer})]
            (t/is (= :object-not-found (th/ex-code (:error out))))
            (t/is (= "viewer" (:role (get-team-invitation (:id team) "erik@example.com"))))
            (t/is (= :editor (get (get-org-roles state) "erik@example.com")))))))))

(t/deftest a-person-invited-as-viewer-is-invited-to-teams-as-viewer
  (with-mocks [_email-mock {:target 'app.email/send-template :return nil}]
    (let [{:keys [owner organization team] :as state} (setup)]
      (insert-organization-invitation (:id organization) "carol@example.com" "viewer")
      (insert-organization-invitation (:id organization) "dan@example.com" "editor")
      (with-redefs [cf/flags     (conj cf/flags :admin-console :email-verification)
                    nitrate/call (nitrate-call state (atom []))]
        (t/is (th/success? (th/command! {::th/type :create-team-invitations
                                         ::rpc/profile-id (:id owner)
                                         :team-id (:id team)
                                         :role :editor
                                         :emails ["carol@example.com" "dan@example.com"]})))
        (t/is (= "viewer" (:role (get-team-invitation (:id team) "carol@example.com"))))
        (t/is (= "editor" (:role (get-team-invitation (:id team) "dan@example.com"))))))))

(defn- team-invitation-token
  ([state]
   (team-invitation-token state :editor))
  ([{:keys [owner invitee team]} role]
   (tokens/generate th/*system*
                    {:iss :team-invitation
                     :exp (ct/in-future "1h")
                     :profile-id (:id owner)
                     :role role
                     :team-id (:id team)
                     :member-email (:email invitee)
                     :member-id (:id invitee)})))

(defn- get-member-flags
  [team-id profile-id]
  (-> (db/get th/*pool* :team-profile-rel {:team-id team-id :profile-id profile-id})
      (select-keys [:is-owner :is-admin :can-edit])))

(defn- get-member-role
  [team-id profile-id]
  (let [rel (db/get th/*pool* :team-profile-rel {:team-id team-id :profile-id profile-id})]
    (cond
      (:is-owner rel) :owner
      (:is-admin rel) :admin
      (:can-edit rel) :editor
      :else           :viewer)))

(t/deftest accepting-a-team-invitation-first-joins-as-viewer
  (let [{:keys [invitee organization team] :as state} (setup)
        team-2 (create-team 2 (:owner state))
        added  (atom [])]
    (insert-organization-invitation (:id organization) (:email invitee) "viewer")
    (insert-team-invitation (:id team) (:email invitee) "editor")
    (insert-team-invitation (:id team-2) (:email invitee) "admin")
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call state added [team team-2])]
      (let [out (th/command! {::th/type :verify-token
                              ::rpc/profile-id (:id invitee)
                              :token (team-invitation-token state)})]
        (t/is (th/success? out))
        (t/is (= [:viewer] (map :role @added)))
        (t/is (= :viewer (get-member-role (:id team) (:id invitee))))
        (t/is (= "viewer" (:role (get-team-invitation (:id team-2) (:email invitee)))))))))

(t/deftest accepting-a-viewer-team-invitation-joins-as-viewer
  (let [{:keys [invitee team] :as state} (setup)
        added (atom [])]
    (insert-team-invitation (:id team) (:email invitee) "viewer")
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call state added)]
      (t/is (th/success? (th/command! {::th/type :verify-token
                                       ::rpc/profile-id (:id invitee)
                                       :token (team-invitation-token state)})))
      (t/is (= [:viewer] (map :role @added))))))

(t/deftest accepting-a-viewer-team-invitation-with-an-editor-one-joins-as-editor
  (let [{:keys [invitee team] :as state} (setup)
        team-2 (create-team 2 (:owner state))
        added  (atom [])]
    (insert-team-invitation (:id team-2) (:email invitee) "editor")
    (insert-team-invitation (:id team) (:email invitee) "viewer")
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call state added [team team-2])]
      (t/is (th/success? (th/command! {::th/type :verify-token
                                       ::rpc/profile-id (:id invitee)
                                       :token (team-invitation-token state :viewer)})))
      (t/is (= [:editor] (map :role @added)))
      (t/is (= :viewer (get-member-role (:id team) (:id invitee))))
      (t/is (= "editor" (:role (get-team-invitation (:id team-2) (:email invitee))))))))

(t/deftest accepting-an-editor-team-invitation-joins-as-editor
  (let [{:keys [invitee team] :as state} (setup)
        added (atom [])]
    (insert-team-invitation (:id team) (:email invitee) "editor")
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call state added)]
      (t/is (th/success? (th/command! {::th/type :verify-token
                                       ::rpc/profile-id (:id invitee)
                                       :token (team-invitation-token state)})))
      (t/is (= [:editor] (map :role @added)))
      (t/is (= :editor (get-member-role (:id team) (:id invitee))))
      (t/testing "an Editor fully owns their Personal Projects"
        (t/is (= {:is-owner true :is-admin true :can-edit true}
                 (get-member-flags (:team-id (first @added)) (:id invitee))))))))

(t/deftest accepting-an-organization-invitation-joins-with-its-org-role
  (let [{:keys [owner invitee organization] :as state} (setup)
        added (atom [])]
    (insert-organization-invitation (:id organization) (:email invitee) "viewer")
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call state added)]
      (let [token (tokens/generate th/*system*
                                   {:iss :team-invitation
                                    :exp (ct/in-future "1h")
                                    :profile-id (:id owner)
                                    :role :viewer
                                    :organization-id (:id organization)
                                    :organization-name (:name organization)
                                    :member-email (:email invitee)
                                    :member-id (:id invitee)})]
        (t/is (th/success? (th/command! {::th/type :verify-token
                                         ::rpc/profile-id (:id invitee)
                                         :token token})))
        (t/is (= [:viewer] (map :role @added)))
        (t/testing "a Viewer owns their Personal Projects read-only"
          (t/is (= {:is-owner true :is-admin false :can-edit false}
                   (get-member-flags (:team-id (first @added)) (:id invitee)))))))))
