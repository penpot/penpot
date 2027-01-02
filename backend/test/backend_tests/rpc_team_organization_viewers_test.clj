;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-team-organization-viewers-test
  "A Viewer of an organization is always viewer in its teams."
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

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- organization-for
  [owner-id]
  {:id (uuid/random)
   :name "Moringa"
   :slug "moringa"
   :owner-id owner-id
   :avatar-bg-url "https://example.com/avatar.svg"
   :permissions {:send-invitations "ownersAndAdmins"
                 :new-team-members "anyone"}})

(defn- nitrate-call
  "Nitrate for a team of `organization` whose Viewers are `viewer-ids`.
  `get-viewers` replaces the Viewers lookup, to make it fail."
  [team-id organization viewer-ids & {:keys [get-viewers]}]
  (fn [_cfg method params]
    (case method
      :get-team-organization
      (if (= team-id (:team-id params))
        {:organization organization :is-your-penpot false}
        {:organization nil :is-your-penpot false})

      :get-team-organization-viewers
      (if get-viewers
        (get-viewers params)
        (if (= team-id (:team-id params)) viewer-ids []))

      :get-organization-members
      []

      nil)))

(defn- nitrate-unavailable
  [_params]
  (throw (ex-info "nitrate down" {:type :nitrate-unavailable})))

(defn- setup
  "A team owned by `owner` with an editor (`editor`) and a Viewer of the
  organization (`viewer`), who is a team viewer as #666 left them."
  []
  (let [owner  (th/create-profile* 1 {:is-active true})
        editor (th/create-profile* 2 {:is-active true})
        viewer (th/create-profile* 3 {:is-active true})
        team   (th/create-team* 1 {:profile-id (:id owner)})]
    (th/create-team-role* {:team-id (:id team) :profile-id (:id editor) :role :editor})
    (th/create-team-role* {:team-id (:id team) :profile-id (:id viewer) :role :viewer})
    {:owner owner
     :editor editor
     :viewer viewer
     :team team
     :organization (organization-for (:id owner))}))

(defn- get-member-role
  [team-id profile-id]
  (let [rel (db/get th/*pool* :team-profile-rel {:team-id team-id :profile-id profile-id})]
    (cond
      (:is-owner rel) :owner
      (:is-admin rel) :admin
      (:can-edit rel) :editor
      :else           :viewer)))

(defn- get-invitation-role
  [team-id email]
  (:role (db/get* th/*pool* :team-invitation {:team-id team-id :email-to email})))

(defn- insert-invitation
  [team-id email role]
  (db/insert! th/*pool* :team-invitation
              {:team-id team-id
               :email-to email
               :role role
               :valid-until (ct/in-future "48h")}))

(t/deftest team-members-flag-organization-viewers
  (let [{:keys [owner editor viewer team organization]} (setup)
        team-id (:id team)
        get-members
        (fn []
          (->> (th/command! {::th/type :get-team-members
                             ::rpc/profile-id (:id owner)
                             :team-id team-id})
               :result
               (into {} (map (juxt :id :is-organization-viewer)))))]

    (t/testing "the Viewers of the organization are flagged"
      (with-redefs [cf/flags     (conj cf/flags :admin-console)
                    nitrate/call (nitrate-call team-id organization #{(:id viewer)})]
        (t/is (= {(:id owner) false (:id editor) false (:id viewer) true}
                 (get-members)))))

    (t/testing "a failed lookup flags nobody instead of failing the list"
      (with-redefs [cf/flags     (conj cf/flags :admin-console)
                    nitrate/call (nitrate-call team-id organization #{(:id viewer)}
                                               :get-viewers nitrate-unavailable)]
        (t/is (= {(:id owner) false (:id editor) false (:id viewer) false}
                 (get-members)))))))

(t/deftest team-invitations-flag-organization-viewers
  (let [{:keys [owner viewer team organization]} (setup)
        team-id (:id team)]
    (insert-invitation team-id (:email viewer) "viewer")
    (insert-invitation team-id "new@example.com" "editor")

    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call team-id organization #{(:id viewer)})]
      (let [invitations (:result (th/command! {::th/type :get-team-invitations
                                               ::rpc/profile-id (:id owner)
                                               :team-id team-id}))]
        (t/is (= {(:email viewer) true "new@example.com" false}
                 (into {} (map (juxt :email :is-organization-viewer)) invitations)))
        (t/is (not-any? #(contains? % :profile-id) invitations))))))

(t/deftest organization-viewer-role-cannot-change
  (let [{:keys [owner editor viewer team organization]} (setup)
        team-id (:id team)
        change-role
        (fn [member role]
          (th/command! {::th/type :update-team-member-role
                        ::rpc/profile-id (:id owner)
                        :team-id team-id
                        :member-id (:id member)
                        :role role}))]

    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call team-id organization #{(:id viewer)})]
      (doseq [role [:editor :admin :owner]]
        (t/testing (str "a Viewer cannot become " (name role))
          (let [out (change-role viewer role)]
            (t/is (= :member-is-organization-viewer (th/ex-code (:error out))))
            (t/is (= :viewer (get-member-role team-id (:id viewer)))))))

      (t/testing "a Viewer can stay viewer"
        (t/is (th/success? (change-role viewer :viewer))))

      (t/testing "an Editor of the organization changes role as usual"
        (t/is (th/success? (change-role editor :admin)))
        (t/is (= :admin (get-member-role team-id (:id editor))))))

    (t/testing "a failed lookup rejects the change"
      (with-redefs [cf/flags     (conj cf/flags :admin-console)
                    nitrate/call (nitrate-call team-id organization #{}
                                               :get-viewers nitrate-unavailable)]
        (let [out (change-role editor :editor)]
          (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
          (t/is (= :admin (get-member-role team-id (:id editor)))))))))

(t/deftest organization-viewer-cannot-receive-team-ownership
  (let [{:keys [owner viewer team organization]} (setup)
        team-id (:id team)]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call team-id organization #{(:id viewer)})]
      (let [out (th/command! {::th/type :leave-team
                              ::rpc/profile-id (:id owner)
                              :id team-id
                              :reassign-to (:id viewer)})]
        (t/is (= :member-is-organization-viewer (th/ex-code (:error out))))
        (t/is (= :owner (get-member-role team-id (:id owner))))
        (t/is (= :viewer (get-member-role team-id (:id viewer))))))))

(t/deftest organization-owner-takes-over-a-team-of-viewers
  (let [owner        (th/create-profile* 1 {:is-active true})
        viewer       (th/create-profile* 2 {:is-active true})
        org-owner    (th/create-profile* 3 {:is-active true})
        outsider     (th/create-profile* 4 {:is-active true})
        team         (th/create-team* 1 {:profile-id (:id owner)})
        team-id      (:id team)
        organization (organization-for (:id org-owner))
        leave-to     (fn [profile]
                       (th/command! {::th/type :leave-team
                                     ::rpc/profile-id (:id owner)
                                     :id team-id
                                     :reassign-to (:id profile)}))]
    (th/create-team-role* {:team-id team-id :profile-id (:id viewer) :role :viewer})
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call team-id organization #{(:id viewer)})]
      (t/testing "nobody else outside the team can"
        (t/is (= :member-does-not-exist (th/ex-code (:error (leave-to outsider)))))
        (t/is (= :owner (get-member-role team-id (:id owner)))))

      (t/testing "a marked organization owner cannot join as successor"
        (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id (:id org-owner)})
        (t/is (= :member-does-not-exist (th/ex-code (:error (leave-to org-owner)))))
        (t/is (= :owner (get-member-role team-id (:id owner))))
        (t/is (nil? (th/db-get :team-profile-rel {:team-id team-id :profile-id (:id org-owner)})))
        (th/db-update! :profile {:deleted-at nil} {:id (:id org-owner)}))

      (t/testing "the organization owner joins the team as its owner"
        (t/is (th/success? (leave-to org-owner)))
        (t/is (= :owner (get-member-role team-id (:id org-owner))))
        (t/is (= :viewer (get-member-role team-id (:id viewer))))
        (t/is (nil? (db/get* th/*pool* :team-profile-rel {:team-id team-id
                                                          :profile-id (:id owner)})))))))

(t/deftest organization-viewer-invitation-role-cannot-change
  (let [{:keys [owner viewer team organization]} (setup)
        team-id (:id team)]
    (insert-invitation team-id (:email viewer) "viewer")
    (insert-invitation team-id "new@example.com" "viewer")

    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call team-id organization #{(:id viewer)})]
      (let [change-role (fn [email role]
                          (th/command! {::th/type :update-team-invitation-role
                                        ::rpc/profile-id (:id owner)
                                        :team-id team-id
                                        :email email
                                        :role role}))]
        (t/testing "the invitation of a Viewer stays viewer"
          (let [out (change-role (:email viewer) :editor)]
            (t/is (= :member-is-organization-viewer (th/ex-code (:error out))))
            (t/is (= "viewer" (get-invitation-role team-id (:email viewer))))))

        (t/testing "the invitation of somebody else changes as usual"
          (t/is (th/success? (change-role "new@example.com" :admin)))
          (t/is (= "admin" (get-invitation-role team-id "new@example.com"))))))))

(t/deftest organization-viewers-are-invited-as-viewers
  (with-mocks [_email-mock {:target 'app.email/send :return nil}]
    (let [{:keys [owner team organization]} (setup)
          ;; Not yet in the team: the Viewer to invite
          invitee (th/create-profile* 4 {:is-active true})
          team-id (:id team)]
      (with-redefs [cf/flags     (conj cf/flags :admin-console :email-verification)
                    nitrate/call (nitrate-call team-id organization #{(:id invitee)})]
        (let [out (th/command! {::th/type :create-team-invitations
                                ::rpc/profile-id (:id owner)
                                :team-id team-id
                                :role :admin
                                :emails [(:email invitee) "new@example.com"]})]
          (t/is (th/success? out))
          (t/is (= "viewer" (get-invitation-role team-id (:email invitee))))
          (t/is (= "admin" (get-invitation-role team-id "new@example.com"))))))))

(t/deftest organization-viewer-accepts-invitation-as-viewer
  (let [{:keys [owner team organization]} (setup)
        invitee (th/create-profile* 4 {:is-active true})
        team-id (:id team)
        ;; Made before the person became a Viewer
        _       (insert-invitation team-id (:email invitee) "editor")
        token   (tokens/generate th/*system*
                                 {:iss :team-invitation
                                  :exp (ct/in-future "1h")
                                  :profile-id (:id owner)
                                  :role :editor
                                  :team-id team-id
                                  :member-email (:email invitee)
                                  :member-id (:id invitee)})
        call    (nitrate-call team-id organization #{(:id invitee)})]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (fn [cfg method params]
                                 (case method
                                   :get-organization-membership-by-team
                                   {:is-member true
                                    :organization-id (:id organization)}
                                   (call cfg method params)))]
      (let [out (th/command! {::th/type :verify-token
                              ::rpc/profile-id (:id invitee)
                              :token token})]
        (t/is (th/success? out))
        (t/is (= :viewer (get-member-role team-id (:id invitee))))))))

(t/deftest teams-without-organization-keep-their-rules
  (let [{:keys [owner viewer team]} (setup)
        team-id (:id team)]
    (with-redefs [cf/flags     (conj cf/flags :admin-console)
                  nitrate/call (nitrate-call (uuid/random) nil #{})]
      (t/is (th/success? (th/command! {::th/type :update-team-member-role
                                       ::rpc/profile-id (:id owner)
                                       :team-id team-id
                                       :member-id (:id viewer)
                                       :role :editor})))
      (t/is (= :editor (get-member-role team-id (:id viewer)))))))

(t/deftest without-admin-console-nitrate-is-never-asked
  (with-mocks [_email-mock {:target 'app.email/send :return nil}]
    (let [{:keys [owner viewer team]} (setup)
          team-id (:id team)
          asked   (atom [])]
      (insert-invitation team-id (:email viewer) "editor")
      (with-redefs [cf/flags     (disj cf/flags :admin-console)
                    nitrate/call (fn [_cfg method _params]
                                   (swap! asked conj method)
                                   (throw (ex-info "nitrate down" {:type :nitrate-unavailable})))]
        (let [members     (th/command! {::th/type :get-team-members
                                        ::rpc/profile-id (:id owner)
                                        :team-id team-id})
              invitations (th/command! {::th/type :get-team-invitations
                                        ::rpc/profile-id (:id owner)
                                        :team-id team-id})]
          (t/is (th/success? members))
          (t/is (not-any? #(contains? % :is-organization-viewer) (:result members)))
          (t/is (= [{:email (:email viewer) :role :editor :expired false}]
                   (:result invitations))))

        (t/is (th/success? (th/command! {::th/type :update-team-member-role
                                         ::rpc/profile-id (:id owner)
                                         :team-id team-id
                                         :member-id (:id viewer)
                                         :role :editor})))
        (t/is (= :editor (get-member-role team-id (:id viewer))))

        (t/is (th/success? (th/command! {::th/type :create-team-invitations
                                         ::rpc/profile-id (:id owner)
                                         :team-id team-id
                                         :role :admin
                                         :emails ["new@example.com"]})))
        (t/is (= "admin" (get-invitation-role team-id "new@example.com")))

        (let [outsider (th/create-profile* 4 {:is-active true})
              out      (th/command! {::th/type :leave-team
                                     ::rpc/profile-id (:id owner)
                                     :id team-id
                                     :reassign-to (:id outsider)})]
          (t/is (= :member-does-not-exist (th/ex-code (:error out))))
          (t/is (= :owner (get-member-role team-id (:id owner)))))

        (t/is (empty? @asked))))))
