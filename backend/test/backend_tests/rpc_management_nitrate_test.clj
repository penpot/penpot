;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-management-nitrate-test
  (:require
   [app.auth.oidc :as oidc]
   [app.common.data :as d]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.db :as db]
   [app.email :as eml]
   [app.http :as-alias http]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.media.svg :as svg]
   [app.msgbus :as mbus]
   [app.nitrate :as nitrate]
   [app.rpc :as-alias rpc]
   [app.rpc.commands.profile :as profile]
   [app.rpc.commands.teams :as teams]
   [app.rpc.management.nitrate :as nmgt]
   [app.storage :as sto]
   [app.util.ssrf :as ssrf]
   [backend-tests.helpers :as th]
   [clojure.set :as set]
   [clojure.test :as t]
   [cuerdas.core :as str]
   [datoteka.fs :as fs]
   [mockery.core :refer [with-mocks]]))

(t/use-fixtures :once (t/compose-fixtures
                       (partial th/init-config [:enable-admin-console])
                       th/init-system))

(t/use-fixtures :each th/database-reset)

(def ^:private real-audit-submit audit/submit)

(t/deftest bulk-create-profiles-emits-default-teams
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}
               nitrate-mock {:target 'app.nitrate/call
                             :return (fn [_cfg method _params]
                                       (case method
                                         :get-organization-membership-by-team
                                         {:is-member false :organization-id nil}
                                         (throw (ex-info "Unexpected Nitrate call" {:method method}))))}]
    (th/with-audit-config (conj cf/flags :nexus :admin-console-bulk-create-profiles)
      (let [email       "bulk-audit@example.com"
            params      {::th/type :bulk-create-profiles
                         :password "Test123!"
                         :emails [email]}
            out         (th/management-command! params)
            retry       (th/management-command! params)
            person      (th/db-get :profile {:email email})
            events      (->> (:call-args-list @audit-mock)
                             (map second)
                             (filter #(= "create-team" (:name %))))
            event       (first events)
            memberships (->> (:call-args-list @audit-mock)
                             (map second)
                             (filter #(= "add-team-member" (:name %)))
                             (filter #(= (:default-team-id person) (get-in % [:props :team-id]))))]
        (t/is (th/success? out))
        (t/is (th/success? retry))
        (t/is (= [email] (get-in retry [:result :skipped])))
        (t/is (= 1 (count events)))
        (t/is (= uuid/zero (:profile-id event)))
        (t/is (= (:default-team-id person) (get-in event [:props :id])
                 (get-in event [:props :team-id])))
        (t/is (true? (get-in event [:props :is-default])))
        (t/is (= 1 (count memberships)))
        (t/is (= uuid/zero (:profile-id (first memberships))))
        (t/is (= (:id person) (get-in (first memberships) [:props :member-id])))))))

(t/deftest authenticate-success
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true
                                         :fullname "Nitrate User"})
          out     (th/management-command! {::th/type :authenticate
                                           ::rpc/profile-id (:id profile)})]
      (t/is (th/success? out))
      (t/is (= (:id profile) (-> out :result :id)))
      (t/is (= "Nitrate User" (-> out :result :name)))
      (t/is (= (:email profile) (-> out :result :email)))
      (t/is (= (:created-at profile) (-> out :result :created-at)))
      (t/is (nil? (-> out :result :photo-url))))))

(t/deftest authenticate-requires-authentication
  (let [out (th/management-command! {::th/type :authenticate})]
    (t/is (not (th/success? out)))
    (t/is (= :authentication (th/ex-type (:error out))))
    (t/is (= :authentication-required (th/ex-code (:error out))))))

(t/deftest authenticate-rejects-a-key-it-does-not-declare
  (let [out (th/management-command! {::th/type :authenticate
                                     ::rpc/auth-key-id :exporter})]
    (t/is (not (th/success? out)))
    (t/is (= :authorization (th/ex-type (:error out))))
    (t/is (= :shared-key-not-allowed (th/ex-code (:error out))))))

(t/deftest create-and-update-organization-invitations-audit-props
  (let [owner-id-ref (atom nil)]
    (with-mocks [email-mock {:target 'app.email/send-template :return nil}
                 audit-mock {:target 'app.loggers.audit/submit :return nil}
                 nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method params]
                                         (when (= method :get-organization-summary)
                                           {:id (:organization-id params)
                                            :name "Acme"
                                            :owner-id @owner-id-ref
                                            :teams []}))}]
      (binding [cf/flags (conj cf/flags :email-verification)]
        (let [owner        (th/create-profile* 101 {:is-active true})
              invitee      (th/create-profile* 102 {:is-active true})
              organization {:id (uuid/random)
                            :name "Acme"
                            :initials "AC"
                            :logo nil
                            :avatar-bg-url nil}
              _            (reset! owner-id-ref (:id owner))
              params       {::th/type :invite-to-organization
                            ::rpc/profile-id (:id owner)
                            :email (:email invitee)
                            :organization organization}
              create-out   (th/management-command! params)
              update-out   (th/management-command! params)
              external-out (th/management-command! (assoc params :email "external@example.com"))
              events       (mapv second (:call-args-list @audit-mock))
              create-event (first (filter #(= "create-organization-invitation" (:name %)) events))
              update-event (first (filter #(= "update-organization-invitation" (:name %)) events))
              external-event
              (first (filter #(= "external@example.com" (get-in % [:props :member-email])) events))]
          (t/is (th/success? create-out))
          (t/is (th/success? update-out))
          (t/is (th/success? external-out))

          (doseq [event [create-event update-event]]
            (t/is (not (contains? (:props event) :event-origin)))
            (t/is (= (str (:id owner))
                     (get-in event [:props :user-who-send-invitation])))
            (t/is (= (:id organization)
                     (get-in event [:props :organization-id])))
            (t/is (= (:email invitee)
                     (get-in event [:props :member-email])))
            (t/is (= (:id invitee)
                     (get-in event [:props :member-id]))))

          (t/is (not (contains? (:props external-event) :member-id))))))))

(t/deftest invite-to-organization-direct-add-attributes-initialization-to-inviter
  (let [owner-id-ref   (atom nil)
        initialization (atom [])]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method params]
                                         (when (= method :get-organization-summary)
                                           {:id (:organization-id params)
                                            :name "Acme"
                                            :owner-id @owner-id-ref
                                            :teams []}))}]
      (let [owner        (th/create-profile* 101 {:is-active true})
            invitee      (th/create-profile* 102 {:is-active true})
            organization {:id (uuid/random)
                          :name "Acme"
                          :initials "AC"
                          :logo nil
                          :avatar-bg-url nil}
            _            (reset! owner-id-ref (:id owner))]
        (with-redefs [cf/flags (-> cf/flags (conj :admin-console) (disj :email-verification))
                      teams/initialize-user-in-organization (fn [_ & args]
                                                              (swap! initialization conj (vec args)))]
          (let [out (th/management-command! {::th/type :invite-to-organization
                                             ::rpc/profile-id (:id owner)
                                             :email (:email invitee)
                                             :organization organization})]
            (t/is (th/success? out))
            (t/is (= [[(:id invitee) (:id organization) (:email invitee) :editor (:id owner)]]
                     @initialization))))))))

(t/deftest invite-to-organization-rejects-non-owner
  (let [organization-summary-ref (atom nil)]
    (with-mocks [email-mock {:target 'app.email/send-template :return nil}
                 nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (when (= method :get-organization-summary)
                                           @organization-summary-ref))}]
      (let [owner           (th/create-profile* 103 {:is-active true})
            attacker        (th/create-profile* 104 {:is-active true})
            organization-id (uuid/random)
            organization    {:id organization-id
                             :name "Trusted Organization"
                             :initials "TO"
                             :logo nil
                             :avatar-bg-url nil}
            _               (reset! organization-summary-ref
                                    {:id organization-id
                                     :name "Trusted Organization"
                                     :owner-id (:id owner)
                                     :teams []})
            out             (th/management-command! {::th/type :invite-to-organization
                                                     ::rpc/profile-id (:id attacker)
                                                     :email "victim@example.com"
                                                     :organization organization})]
        (t/is (not (th/success? out)))
        (t/is (= :not-found (th/ex-type (:error out))))
        (t/is (= :object-not-found (th/ex-code (:error out))))
        (t/is (not (:called? @email-mock)))))))

(t/deftest invite-to-organization-rejects-unknown-organization
  (with-mocks [email-mock {:target 'app.email/send-template :return nil}
               nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile         (th/create-profile* 105 {:is-active true})
          organization-id (uuid/random)
          out             (th/management-command! {::th/type :invite-to-organization
                                                   ::rpc/profile-id (:id profile)
                                                   :email "victim@example.com"
                                                   :organization {:id organization-id
                                                                  :name "Fabricated Organization"
                                                                  :initials "FO"
                                                                  :logo "https://evil.example/logo.png"
                                                                  :avatar-bg-url nil}})]
      (t/is (not (th/success? out)))
      (t/is (= :not-found (th/ex-type (:error out))))
      (t/is (= :object-not-found (th/ex-code (:error out))))
      (t/is (not (:called? @email-mock))))))

(t/deftest invite-to-organization-uses-authoritative-branding
  (let [organization-summary-ref (atom nil)]
    (with-mocks [email-mock {:target 'app.email/send-template :return nil}
                 nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (when (= method :get-organization-summary)
                                           @organization-summary-ref))}]
      (binding [cf/flags (conj cf/flags :email-verification)]
        (let [owner           (th/create-profile* 106 {:is-active true})
              organization-id (uuid/random)
              logo-id         (uuid/random)
              _               (reset! organization-summary-ref
                                      {:id organization-id
                                       :name "Trusted Organization"
                                       :owner-id (:id owner)
                                       :logo-id logo-id
                                       :avatar-bg-url "https://trusted.example/avatar.svg"
                                       :sso-active true
                                       :teams []})
              out             (th/management-command! {::th/type :invite-to-organization
                                                       ::rpc/profile-id (:id owner)
                                                       :email "victim@example.com"
                                                       :organization {:id organization-id
                                                                      :name "Fabricated Bank"
                                                                      :initials "FB"
                                                                      :logo "https://evil.example/logo.png"
                                                                      :avatar-bg-url "https://evil.example/avatar.svg"
                                                                      :sso-active false}})
              email-params    (second (:call-args @email-mock))
              organization    (:organization email-params)]
          (t/is (th/success? out))
          (t/is (= "Trusted Organization" (:name organization)))
          (t/is (= "" (:initials organization)))
          (t/is (str/ends-with? (str (:logo organization))
                                (str "/assets/by-id/" logo-id)))
          (t/is (nil? (:avatar-bg-url organization)))
          (t/is (true? (:sso-active organization))))))))

(t/deftest get-penpot-version
  (let [out     (th/management-command! {::th/type :get-penpot-version})
        version (-> out :result :version)]
    (t/is (th/success? out))
    (t/is (= #{:full :branch :base :main :major :minor :patch :modifier :commit :commit-hash}
             (set (keys version))))
    (doseq [k [:full :branch :base :main :major :minor :patch :modifier :commit :commit-hash]]
      (t/is (or (nil? (get version k))
                (string? (get version k)))))
    (t/is (= cf/version version))))

(t/deftest get-air-gapped
  (let [out (th/management-command! {::th/type :get-air-gapped})]
    (t/is (th/success? out))
    (t/is (false? (-> out :result :air-gapped))))
  (binding [cf/flags (conj cf/flags :air-gapped-conf)]
    (let [out (th/management-command! {::th/type :get-air-gapped})]
      (t/is (th/success? out))
      (t/is (true? (-> out :result :air-gapped))))))

(t/deftest get-teams-returns-only-owned-non-default-non-deleted
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile      (th/create-profile* 1 {:is-active true})
          other        (th/create-profile* 2 {:is-active true})
          owned-team   (th/create-team* 1 {:profile-id (:id profile)})
          deleted-team (th/create-team* 2 {:profile-id (:id profile)})
          _            (th/db-update! :team
                                      {:deleted-at (ct/now)}
                                      {:id (:id deleted-team)})
          other-team   (th/create-team* 3 {:profile-id (:id other)})
          _            (th/create-team-role* {:team-id (:id other-team)
                                              :profile-id (:id profile)
                                              :role :editor})
          out          (th/management-command! {::th/type :get-teams
                                                ::rpc/profile-id (:id profile)})]
      (t/is (th/success? out))
      (t/is (= #{(:id owned-team)}
               (->> out :result (map :id) set)))
      (t/is (= #{(:name owned-team)}
               (->> out :result (map :name) set))))))

(t/deftest get-member-teams-returns-all-active-memberships
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile      (th/create-profile* 1 {:is-active true})
          other        (th/create-profile* 2 {:is-active true})
          default-team (th/db-get :team {:id (:default-team-id profile)})
          owned-team   (th/create-team* 1 {:profile-id (:id profile)})
          member-team  (th/create-team* 2 {:profile-id (:id other)})
          _            (th/create-team-role* {:team-id (:id member-team)
                                              :profile-id (:id profile)
                                              :role :editor})
          deleted-team (th/create-team* 3 {:profile-id (:id profile)})
          _            (th/db-update! :team
                                      {:deleted-at (ct/now)}
                                      {:id (:id deleted-team)})
          out          (th/management-command! {::th/type :get-member-teams
                                                ::rpc/profile-id (:id profile)})]
      (t/is (th/success? out))
      (let [teams-by-id (->> out :result (d/index-by :id))]
        (t/is (= #{(:id default-team) (:id owned-team) (:id member-team)}
                 (set (keys teams-by-id))))
        (t/is (true? (get-in teams-by-id [(:id default-team) :is-default])))
        (t/is (false? (get-in teams-by-id [(:id owned-team) :is-default])))
        (t/is (false? (get-in teams-by-id [(:id member-team) :is-default])))))))

(t/deftest get-organization-member-teams-returns-roles-within-given-teams
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile      (th/create-profile* 1 {:is-active true})
          other        (th/create-profile* 2 {:is-active true})
          owned-team   (th/create-team* 1 {:profile-id (:id profile)})
          admin-team   (th/create-team* 2 {:profile-id (:id other)})
          editor-team  (th/create-team* 3 {:profile-id (:id other)})
          viewer-team  (th/create-team* 4 {:profile-id (:id other)})
          foreign-team (th/create-team* 5 {:profile-id (:id other)})
          not-member   (th/create-team* 6 {:profile-id (:id other)})
          deleted-team (th/create-team* 7 {:profile-id (:id profile)})
          _            (th/db-update! :team
                                      {:deleted-at (ct/now)}
                                      {:id (:id deleted-team)})
          _            (doseq [[team role] [[admin-team :admin]
                                            [editor-team :editor]
                                            [viewer-team :viewer]
                                            [foreign-team :editor]]]
                         (th/create-team-role* {:team-id (:id team)
                                                :profile-id (:id profile)
                                                :role role}))
          team-ids     (mapv :id [owned-team admin-team editor-team viewer-team
                                  not-member deleted-team
                                  {:id (:default-team-id profile)}])
          out          (th/management-command! {::th/type :get-organization-member-teams
                                                ::rpc/profile-id (:id other)
                                                :profile-id (:id profile)
                                                :team-ids team-ids})]
      (t/is (th/success? out))
      (t/is (= {(:id owned-team)  :owner
                (:id admin-team)  :admin
                (:id editor-team) :editor
                (:id viewer-team) :viewer}
               (->> out :result (map (juxt :id :role)) (into {}))))
      (t/is (= (:name owned-team)
               (->> out :result (d/seek #(= (:id owned-team) (:id %))) :name))))))

(t/deftest get-organization-member-teams-empty-team-ids
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          out     (th/management-command! {::th/type :get-organization-member-teams
                                           ::rpc/profile-id (:id profile)
                                           :profile-id (:id profile)
                                           :team-ids []})]
      (t/is (th/success? out))
      (t/is (= [] (:result out))))))

(t/deftest get-organization-team-roles-returns-owners-and-admins-only
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [owner        (th/create-profile* 1 {:is-active true})
          admin        (th/create-profile* 2 {:is-active true})
          editor       (th/create-profile* 3 {:is-active true})
          viewer       (th/create-profile* 4 {:is-active true})
          deleted      (th/create-profile* 5 {:is-active true})
          team         (th/create-team* 1 {:profile-id (:id owner)})
          deleted-team (th/create-team* 2 {:profile-id (:id owner)})
          _            (th/db-update! :team
                                      {:deleted-at (ct/now)}
                                      {:id (:id deleted-team)})
          _            (doseq [[profile role] [[admin :admin]
                                               [editor :editor]
                                               [viewer :viewer]
                                               [deleted :admin]]]
                         (th/create-team-role* {:team-id (:id team)
                                                :profile-id (:id profile)
                                                :role role}))
          _            (th/db-update! :profile
                                      {:deleted-at (ct/now)}
                                      {:id (:id deleted)})
          team-ids     (mapv :id [team deleted-team {:id (:default-team-id owner)}])
          out          (th/management-command! {::th/type :get-organization-team-roles
                                                ::rpc/profile-id (:id owner)
                                                :team-ids team-ids})]
      (t/is (th/success? out))
      (t/is (= {(:id owner) :owner
                (:id admin) :admin}
               (->> out :result (map (juxt :profile-id :role)) (into {}))))
      (t/is (= #{(:id team)} (into #{} (map :team-id) (:result out))))
      (t/is (= [(:name team)] (->> out :result (map :team-name) distinct))))))

(t/deftest get-organization-team-roles-empty-team-ids
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          out     (th/management-command! {::th/type :get-organization-team-roles
                                           ::rpc/profile-id (:id profile)
                                           :team-ids []})]
      (t/is (th/success? out))
      (t/is (= [] (:result out))))))

(t/deftest update-profile-theme-updates-only-theme
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true
                                         :fullname "Nitrate User"
                                         :lang "es"
                                         :theme "light"})
          _       (th/db-update! :profile
                                 {:lang "es"}
                                 {:id (:id profile)})
          out     (th/management-command! {::th/type :update-profile-theme
                                           ::rpc/profile-id (:id profile)
                                           :theme "dark"})
          saved   (-> (th/db-get :profile {:id (:id profile)})
                      (profile/decode-row))]
      (t/is (th/success? out))
      (t/is (= "dark" (:theme saved)))
      (t/is (= "Nitrate User" (:fullname saved)))
      (t/is (= "es" (:lang saved))))))

(t/deftest update-profile-theme-rejects-invalid-theme
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          out     (th/management-command! {::th/type :update-profile-theme
                                           ::rpc/profile-id (:id profile)
                                           :theme "invalid"})
          error   (:error out)]
      (t/is (th/ex-info? error))
      (t/is (th/ex-of-type? error :validation))
      (t/is (th/ex-of-code? error :params-validation)))))

(t/deftest update-profile-props-merges-onboarding-props
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          out     (th/management-command! {::th/type :update-profile-props
                                           ::rpc/profile-id (:id profile)
                                           :props {:nitrate-onboarding-viewed true
                                                   :onboarding-questions-answered true
                                                   :onboarding-questions
                                                   {:role "developer"
                                                    :company-size "2-100"}}})
          saved   (-> (th/db-get :profile {:id (:id profile)})
                      (profile/decode-row))]
      (t/is (th/success? out))
      (t/is (true? (get-in saved [:props :nitrate-onboarding-viewed])))
      (t/is (true? (get-in saved [:props :onboarding-questions-answered])))
      (t/is (= {:role "developer" :company-size "2-100"}
               (get-in saved [:props :onboarding-questions]))))))

(t/deftest notify-team-change-publishes-event
  (let [team-id          (uuid/random)
        organization-id  (uuid/random)
        organization     {:id organization-id
                          :name "Acme Inc"
                          :slug "acme-inc"
                          :owner-id (uuid/random)
                          :avatar-bg-url "http://example.com/avatar.svg"}
        calls            (atom [])
        out              (with-redefs [mbus/pub! (fn [_cfg & {:keys [topic message]}]
                                                   (swap! calls conj {:topic topic
                                                                      :message message}))]
                           (th/management-command! {::th/type :notify-team-change
                                                    :id team-id
                                                    :is-your-penpot false
                                                    :organization organization}))]
    (t/is (th/success? out))
    (t/is (= 1 (count @calls)))
    (t/is (= team-id (-> @calls first :topic)))
    (let [msg (-> @calls first :message)]
      (t/is (= :team-organization-change (:type msg)))
      (t/is (= nil (:notification msg)))
      (t/is (= team-id (-> msg :team :id)))
      (t/is (= false (-> msg :team :is-your-penpot)))
      (t/is (= (:id organization) (-> msg :team :organization :id)))
      (t/is (= (:name organization) (-> msg :team :organization :name)))
      (t/is (= (:slug organization) (-> msg :team :organization :slug)))
      (t/is (= (:owner-id organization) (-> msg :team :organization :owner-id)))
      (t/is (= (:avatar-bg-url organization) (str (-> msg :team :organization :avatar-bg-url)))))))

(t/deftest notify-team-removal-publishes-event
  (let [team-id           (uuid/random)
        organization-name "OrgA"
        calls             (atom [])
        out               (with-redefs [mbus/pub! (fn [_cfg & {:keys [topic message]}]
                                                    (swap! calls conj {:topic topic
                                                                       :message message}))]
                            (th/management-command! {::th/type :notify-team-change
                                                     :id team-id
                                                     :organization {:name organization-name}}))]
    (t/is (th/success? out))
    (t/is (= 1 (count @calls)))
    (t/is (= team-id (-> @calls first :topic)))
    (let [msg (-> @calls first :message)]
      (t/is (= :team-organization-change (:type msg)))
      (t/is (= "dashboard.team-no-longer-belong-organization" (:notification msg)))
      (t/is (= team-id (-> msg :team :id)))
      (t/is (= organization-name (-> msg :team :organization :name)))
      (t/is (nil? (-> msg :team :organization :id))))))

(t/deftest notify-user-added-to-organization-creates-default-organization-team
  (with-mocks [nitrate-mock {:target 'app.nitrate/call
                             :return (fn [_ m _]
                                       (case m
                                         :set-team-organization {:success true}
                                         nil))}]
    (let [profile      (th/create-profile* 1 {:is-active true})
          before-teams (->> (th/db-query :team-profile-rel {:profile-id (:id profile)
                                                            :is-owner true})
                            (map :team-id)
                            set)
          out          (th/management-command! {::th/type :notify-user-added-to-organization
                                                :profile-id (:id profile)
                                                :organization-id (uuid/random)
                                                :role "owner"})
          after-teams  (->> (th/db-query :team-profile-rel {:profile-id (:id profile)
                                                            :is-owner true})
                            (map :team-id)
                            set)
          new-team-id  (first (set/difference after-teams before-teams))
          new-team     (th/db-get :team {:id new-team-id})]
      (t/is (th/success? out))
      (t/is (= 1 (count (set/difference after-teams before-teams))))
      (t/is (= "Personal Projects" (:name new-team)))
      (t/is (true? (:is-default new-team))))))

(t/deftest get-managed-profiles-returns-unique-members-for-owned-teams
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [owner     (th/create-profile* 1 {:is-active true})
          member1   (th/create-profile* 2 {:is-active true})
          member2   (th/create-profile* 3 {:is-active true})
          team1     (th/create-team* 1 {:profile-id (:id owner)})
          team2     (th/create-team* 2 {:profile-id (:id owner)})
          _         (th/create-team-role* {:team-id (:id team1)
                                           :profile-id (:id member1)
                                           :role :editor})
          _         (th/create-team-role* {:team-id (:id team1)
                                           :profile-id (:id member2)
                                           :role :editor})
          _         (th/create-team-role* {:team-id (:id team2)
                                           :profile-id (:id member1)
                                           :role :editor})
          out       (th/management-command! {::th/type :get-managed-profiles
                                             ::rpc/profile-id (:id owner)})]
      (t/is (th/success? out))
      (t/is (= #{(:id member1) (:id member2)}
               (->> out :result (map :id) set)))
      (t/is (= #{(:email member1) (:email member2)}
               (->> out :result (map :email) set))))))

(t/deftest get-teams-summary-returns-teams-and-files-count
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          team1   (th/create-team* 1 {:profile-id (:id profile)})
          team2   (th/create-team* 2 {:profile-id (:id profile)})
          proj1   (th/create-project* 1 {:profile-id (:id profile)
                                         :team-id (:id team1)})
          proj2   (th/create-project* 2 {:profile-id (:id profile)
                                         :team-id (:id team2)})
          _       (th/create-file* 1 {:profile-id (:id profile)
                                      :project-id (:id proj1)})
          _       (th/create-file* 2 {:profile-id (:id profile)
                                      :project-id (:id proj2)})
          out     (th/management-command! {::th/type :get-teams-summary
                                           ::rpc/profile-id (:id profile)
                                           :ids [(:id team1) (:id team2)]})]
      (t/is (th/success? out))
      (t/is (= 2 (-> out :result :num-files)))
      (t/is (= #{(:id team1) (:id team2)}
               (->> out :result :teams (map :id) set))))))

(t/deftest get-teams-detail-last-activity-reflects-file-modifications
  (let [organization-summary-ref (atom nil)]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-summary @organization-summary-ref
                                           nil))}]
      (let [profile                  (th/create-profile* 1 {:is-active true})
            team                     (th/create-team* 1 {:profile-id (:id profile)})
            organization-id          (uuid/random)
            organization-summary              {:id organization-id
                                               :teams [{:id (:id team)}]}
            _                        (reset! organization-summary-ref organization-summary)
            params                   {::th/type :get-teams-detail
                                      ::rpc/profile-id (:id profile)
                                      :organization-id organization-id}
            call!                    (fn [] (th/management-command! params))

            empty-out                (call!)
            empty-team               (-> empty-out :result first)

            project                  (th/create-project* 1 {:profile-id (:id profile)
                                                            :team-id (:id team)})
            file                     (th/create-file* 1 {:profile-id (:id profile)
                                                         :project-id (:id project)})
            file-after-create        (th/db-get :file {:id (:id file)})
            project-after-create     (th/db-get :project {:id (:id project)})
            expected-activity-create (if (.isAfter (:modified-at file-after-create)
                                                   (:modified-at project-after-create))
                                       (:modified-at file-after-create)
                                       (:modified-at project-after-create))

            with-file-out            (call!)
            with-file                (-> with-file-out :result first)

            new-activity             (ct/in-future "1h")
            _                        (th/db-update! :file
                                                    {:modified-at new-activity}
                                                    {:id (:id file)})
            file-after-update        (th/db-get :file {:id (:id file)})

            updated-out              (call!)
            updated-team             (-> updated-out :result first)]

        (t/is (th/success? empty-out))
        (t/is (= (:id team) (:id empty-team)))
        (t/is (nil? (:last-activity-at empty-team)))

        (t/is (th/success? with-file-out))
        (t/is (= (:id team) (:id with-file)))
        (t/is (= expected-activity-create (:last-activity-at with-file)))

        (t/is (th/success? updated-out))
        (t/is (= (:id team) (:id updated-team)))
        (t/is (= (:modified-at file-after-update) (:last-activity-at updated-team)))
        (t/is (not= (:last-activity-at with-file) (:last-activity-at updated-team)))))))

(t/deftest get-owned-teams-detail-returns-owned-teams-with-counts-and-members
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile      (th/create-profile* 1 {:is-active true})
          member       (th/create-profile* 2 {:is-active true})
          stranger     (th/create-profile* 3 {:is-active true})
          team         (th/create-team* 1 {:profile-id (:id profile)})
          _            (th/create-team-role* {:team-id (:id team)
                                              :profile-id (:id member)
                                              :role :editor})
          project      (th/create-project* 1 {:profile-id (:id profile)
                                              :team-id (:id team)})
          _            (th/create-file* 1 {:profile-id (:id profile)
                                           :project-id (:id project)})
          empty-team   (th/create-team* 2 {:profile-id (:id profile)})
          deleted-team (th/create-team* 3 {:profile-id (:id profile)})
          _            (th/db-update! :team
                                      {:deleted-at (ct/now)}
                                      {:id (:id deleted-team)})
          foreign-team (th/create-team* 4 {:profile-id (:id stranger)})
          _            (th/create-team-role* {:team-id (:id foreign-team)
                                              :profile-id (:id profile)
                                              :role :admin})
          out          (th/management-command! {::th/type :get-owned-teams-detail
                                                ::rpc/profile-id (:id profile)})
          teams        (d/index-by :id (:result out))
          summarize    (fn [team]
                         (-> (select-keys team [:name :num-projects :num-files :num-members])
                             (assoc :member-ids (set (:member-ids team)))))]

      (t/is (th/success? out))
      (t/is (= #{(:id team) (:id empty-team)} (set (keys teams))))
      (t/is (= {:name         (:name team)
                :num-projects 1
                :num-files    1
                :num-members  2
                :member-ids   #{(:id profile) (:id member)}}
               (summarize (get teams (:id team)))))
      (t/is (= {:name         (:name empty-team)
                :num-projects 0
                :num-files    0
                :num-members  1
                :member-ids   #{(:id profile)}}
               (summarize (get teams (:id empty-team))))))))

(t/deftest get-owned-teams-detail-returns-empty-when-owning-no-teams
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          out     (th/management-command! {::th/type :get-owned-teams-detail
                                           ::rpc/profile-id (:id profile)})]
      (t/is (th/success? out))
      (t/is (= [] (:result out))))))

(t/deftest deleting-an-organization-does-not-extend-a-personal-projects-teams-deadline
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1)
          team-id (:id (th/create-team* 1 {:profile-id (:id profile)}))
          expired (ct/truncate (ct/in-past "1h") :micros)]
      (th/db-update! :team {:deleted-at expired} {:id team-id})
      (nmgt/manage-deleted-organization-teams th/*system*
                                              {:organization-id (uuid/next)
                                               :organization-name "Acme"
                                               :teams [{:id team-id :is-your-penpot true}]})
      (t/is (= expired (:deleted-at (th/db-get :team {:id team-id} {::db/remove-deleted false}))))
      (t/is (empty? (th/db-query :job {:name "delete-object"}))))))

(t/deftest notify-organization-deletion-prefixes-teams-and-publishes-organization-deleted-event
  ;; --- Deferred organization-summary: nil during setup, filled before RPC ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: return nil during profile/team creation,
       ;; then serve the computed organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method params]
                               (if @organization-summary-ref
                                 @organization-summary-ref
                                 nil))}
       ;; --- Message bus mock: capture published events ---
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      ;; --- Setup: create a profile with two teams ---
      (let [profile           (th/create-profile* 1 {:is-active true})
            ;; --- Team with files: should be kept and renamed ---
            team-with-files   (th/db-get :team {:id (:default-team-id profile)})
            project           (th/create-project* 1 {:profile-id (:id profile)
                                                     :team-id (:id team-with-files)})
            _                 (th/create-file* 1 {:profile-id (:id profile)
                                                  :project-id (:id project)})
            ;; --- Empty team: should be soft-deleted ---
            empty-team        (th/create-team* 1 {:profile-id (:id profile)})

            ;; --- Data needed by the RPC call ---
            organization-id   (uuid/random)
            organization-name "Acme / Design"
            expected-start    (str "[" (d/sanitize-string organization-name) "] ")
            ;; --- Org-summary that nitrate would return ---
            organization-summary       {:id organization-id
                                        :name organization-name
                                        :teams [{:id (:id team-with-files)
                                                 :is-your-penpot true}
                                                {:id (:id empty-team)
                                                 :is-your-penpot true}]}
            ;; --- Publish organization-summary so the mock can serve it ---
            _                 (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: notify Penpot that an organization is deleted ---
            out               (th/management-command! {::th/type :notify-organization-deletion
                                                       ::rpc/profile-id (:id profile)
                                                       :organization-id organization-id})

            ;; --- Fetch teams post-deletion to verify mutations ---
            updated-with-files (th/db-get :team {:id (:id team-with-files)} {::db/remove-deleted false})
            updated-empty      (th/db-get :team {:id (:id empty-team)} {::db/remove-deleted false})]

        ;; --- Verify: nitrate was queried for the organization summary ---
        (let [[_ method params] (:call-args @nitrate-mock)]
          (t/is (= :get-organization-summary method))
          (t/is (= {:organization-id organization-id} params)))

        ;; --- Verify: RPC returns success with no result payload ---
        (t/is (th/success? out))
        (t/is (nil? (:result out)))

        ;; --- Verify: team with files is kept, default flag removed, name prefixed ---
        (t/is (false? (:is-default updated-with-files)))
        (t/is (str/starts-with? (:name updated-with-files) expected-start))
        (t/is (nil? (:deleted-at updated-with-files)))

        ;; --- Verify: empty team is marked as a root-only deletion ---
        (t/is (some? (:deleted-at updated-empty)))
        (t/is (empty? (th/db-query :job {:name "delete-object"})))

        ;; --- Verify: exactly one organization-deleted event is published on the message bus ---
        (t/is (:called? @mbus-mock))
        (let [msg (apply hash-map (rest (:call-args @mbus-mock)))]
          (t/is (= organization-id (:topic msg)))
          (t/is (= :organization-deleted (:type (:message msg))))
          (t/is (= organization-id (:organization-id (:message msg))))
          (t/is (= organization-name (:organization-name (:message msg))))
          (t/is (= #{(:id team-with-files) (:id empty-team)}
                   (set (:teams (:message msg)))))
          (t/is (= #{(:id empty-team)}
                   (set (:deleted-teams (:message msg))))))))))

(t/deftest notify-organization-deletion-emits-team-update-for-kept-default
  (let [summary-ref (atom nil)]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg _method _params] @summary-ref)}
                 wrk-mock     {:target 'app.jobs/submit :return nil}
                 mbus-mock    {:target 'app.msgbus/pub! :return nil}]
      (let [profile           (th/create-profile* 1 {:is-active true})
            team              (th/db-get :team {:id (:default-team-id profile)})
            project           (th/create-project* 1 {:profile-id (:id profile)
                                                     :team-id (:id team)})
            _                 (th/create-file* 1 {:profile-id (:id profile)
                                                  :project-id (:id project)})
            organization-id   (uuid/random)
            _                 (reset! summary-ref
                                      {:id organization-id
                                       :name "Acme"
                                       :teams [{:id (:id team)
                                                :is-your-penpot true}]})
            _                 (th/db-exec! ["DELETE FROM audit_log"])]
        (with-redefs [audit/submit      real-audit-submit
                      cf/audit-persist? true]
          (let [out    (th/management-command! {::th/type :notify-organization-deletion
                                                ::rpc/profile-id (:id profile)
                                                :organization-id organization-id})
                events (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = 'update-team'"])
                            (mapv #(update % :props db/decode-transit-pgobject)))]
            (t/is (th/success? out))
            (t/is (= 1 (count events)))
            (let [event (first events)]
              (t/is (= (:id profile) (:profile-id event)))
              (t/is (= (:id team) (get-in event [:props :id])))
              (t/is (= (:id team) (get-in event [:props :team-id])))
              (t/is (= (str "[Acme] " (:name team))
                       (get-in event [:props :name])))
              (t/is (false? (get-in event [:props :is-default]))))))))))

(t/deftest notify-organization-change-sso-publishes-event
  (let [organization-id (uuid/random)
        calls           (atom [])
        out             (with-redefs [mbus/pub! (fn [_cfg & {:keys [topic message]}]
                                                  (swap! calls conj {:topic topic
                                                                     :message message}))]
                          (th/management-command! {::th/type :notify-organization-sso-change
                                                   ::rpc/profile-id (uuid/random)
                                                   :organization-id organization-id
                                                   :updated-props true
                                                   :announce-activation false}))]
    (t/is (th/success? out))
    (t/is (= 1 (count @calls)))
    (t/is (= organization-id (-> @calls first :topic)))
    (let [msg (-> @calls first :message)]
      (t/is (= :organization-change-sso (:type msg)))
      (t/is (= organization-id (:organization-id msg))))))

(t/deftest notify-organization-member-role-change-publishes-event
  (let [organization-id (uuid/random)
        profile-id      (uuid/random)
        calls           (atom [])
        out             (with-redefs [mbus/pub! (fn [_cfg & {:keys [topic message]}]
                                                  (swap! calls conj {:topic topic
                                                                     :message message}))]
                          (th/management-command! {::th/type :notify-organization-member-role-change
                                                   ::rpc/profile-id (uuid/random)
                                                   :organization-id organization-id
                                                   :profile-id profile-id
                                                   :role :editor}))]
    (t/is (th/success? out))
    (t/is (= [{:topic organization-id
               :message {:type :organization-member-role-change
                         :organization-id organization-id
                         :profile-id profile-id
                         :role :editor}}]
             @calls))))

(t/deftest notify-organization-sso-change-emits-token-revoked-when-updated-props
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (let [organization-id (uuid/random)
          out             (with-redefs [mbus/pub! (constantly nil)]
                            (th/management-command! {::th/type :notify-organization-sso-change
                                                     :organization-id organization-id
                                                     :updated-props true
                                                     :announce-activation false}))
          revoked         (->> (:call-args-list @audit-mock)
                               (map second)
                               (filter #(= "organization-sso-token-revoked" (:name %))))]
      (t/is (th/success? out))
      (t/is (= 1 (count revoked)))
      (t/is (= uuid/zero (:profile-id (first revoked))))
      (t/is (= {:organization-id organization-id} (:props (first revoked))))))

  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (let [out (with-redefs [mbus/pub! (constantly nil)]
                (th/management-command! {::th/type :notify-organization-sso-change
                                         :organization-id (uuid/random)
                                         :updated-props false
                                         :announce-activation false}))
          revoked (->> (:call-args-list @audit-mock)
                       (map second)
                       (filter #(= "organization-sso-token-revoked" (:name %))))]
      (t/is (th/success? out))
      (t/is (empty? revoked)))))

(t/deftest notify-user-organizations-deletion-renames-or-deletes-teams-and-publishes-per-organization-events
  ;; --- Deferred owned-organizations: nil during setup, filled before RPC ---
  (let [owned-organizations-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: return nil during profile/team creation,
       ;; then serve the computed owned-organizations once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method _params]
                               (case method
                                 :get-owned-organizations @owned-organizations-ref
                                 nil))}
       ;; --- Message bus mock: capture published events ---
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      ;; --- Setup: create a profile with teams across two organizations ---
      (let [profile            (th/create-profile* 1 {:is-active true})
            ;; --- Org-1: team with files: kept and renamed ---
            organization-1-team-files   (th/db-get :team {:id (:default-team-id profile)})
            organization-1-proj         (th/create-project* 1 {:profile-id (:id profile)
                                                               :team-id (:id organization-1-team-files)})
            _                  (th/create-file* 1 {:profile-id (:id profile)
                                                   :project-id (:id organization-1-proj)})
            ;; --- Org-1: empty team: soft-deleted ---
            organization-1-team-empty   (th/create-team* 1 {:profile-id (:id profile)})

            ;; --- Org-2: team with files: kept and renamed ---
            organization-2-team-files   (th/create-team* 2 {:profile-id (:id profile)})
            organization-2-proj         (th/create-project* 2 {:profile-id (:id profile)
                                                               :team-id (:id organization-2-team-files)})
            _                  (th/create-file* 2 {:profile-id (:id profile)
                                                   :project-id (:id organization-2-proj)})
            ;; --- Org-2: empty team: soft-deleted ---
            organization-2-team-empty   (th/create-team* 3 {:profile-id (:id profile)})

            ;; --- Data needed by the RPC call ---
            organization-1-id           (uuid/random)
            organization-2-id           (uuid/random)
            organization-1-name         "Org One / Design"
            organization-2-name         "Org Two"
            organization-1-prefix       (str "[" (d/sanitize-string organization-1-name) "] ")
            organization-2-prefix       (str "[" (d/sanitize-string organization-2-name) "] ")
            ;; --- Owned-organizations that nitrate would return ---
            owned-organizations         [{:id organization-1-id
                                          :name organization-1-name
                                          :teams [{:id (:id organization-1-team-files)
                                                   :is-your-penpot true}
                                                  {:id (:id organization-1-team-empty)
                                                   :is-your-penpot true}]}
                                         {:id organization-2-id
                                          :name organization-2-name
                                          :teams [{:id (:id organization-2-team-files)
                                                   :is-your-penpot true}
                                                  {:id (:id organization-2-team-empty)
                                                   :is-your-penpot true}]}]
            ;; --- Publish owned-organizations so the mock can serve it ---
            _                  (reset! owned-organizations-ref owned-organizations)

            ;; --- Exercise: notify Penpot that the user's organizations are deleted ---
            out                (th/management-command! {::th/type :notify-user-organizations-deletion
                                                        ::rpc/profile-id (:id profile)
                                                        :profile-id (:id profile)})

            ;; --- Fetch teams post-deletion to verify mutations ---
            organization-1-updated-files (th/db-get :team {:id (:id organization-1-team-files)} {::db/remove-deleted false})
            organization-1-updated-empty (th/db-get :team {:id (:id organization-1-team-empty)} {::db/remove-deleted false})
            organization-2-updated-files (th/db-get :team {:id (:id organization-2-team-files)} {::db/remove-deleted false})
            organization-2-updated-empty (th/db-get :team {:id (:id organization-2-team-empty)} {::db/remove-deleted false})

            ;; --- Extract published messages from the message bus mock ---
            msgs              (->> (:call-args-list @mbus-mock)
                                   (map #(apply hash-map (rest %)))
                                   (map :message)
                                   vec)
            organization-msg           (fn [organization-name]
                                         (first (filter #(= organization-name (:organization-name %)) msgs)))]

        ;; --- Verify: nitrate was queried for owned organizations with correct params ---
        (let [[_ method params] (:call-args @nitrate-mock)]
          (t/is (= :get-owned-organizations method))
          (t/is (= {:profile-id (:id profile)} params)))

        ;; --- Verify: RPC returns success with no result payload ---
        (t/is (th/success? out))
        (t/is (nil? (:result out)))

        ;; --- Verify: organization-1 team with files kept, renamed, default flag removed ---
        (t/is (false? (:is-default organization-1-updated-files)))
        (t/is (str/starts-with? (:name organization-1-updated-files) organization-1-prefix))
        (t/is (nil? (:deleted-at organization-1-updated-files)))
        ;; --- Verify: organization-1 empty team soft-deleted ---
        (t/is (some? (:deleted-at organization-1-updated-empty)))

        ;; --- Verify: organization-2 team with files kept, renamed, default flag removed ---
        (t/is (false? (:is-default organization-2-updated-files)))
        (t/is (str/starts-with? (:name organization-2-updated-files) organization-2-prefix))
        (t/is (nil? (:deleted-at organization-2-updated-files)))
        ;; --- Verify: organization-2 empty team soft-deleted ---
        (t/is (some? (:deleted-at organization-2-updated-empty)))

        ;; --- Verify: each empty team has its own root-only marker ---
        (t/is (empty? (th/db-query :job {:name "delete-object"})))

        ;; --- Verify: one organization-deleted event per organization, all on correct topic ---
        (t/is (= 2 (count msgs)))
        (t/is (every? #(contains? #{organization-1-id organization-2-id} (:topic %))
                      (->> (:call-args-list @mbus-mock)
                           (map #(apply hash-map (rest %))))))
        (t/is (= #{:organization-deleted} (set (map :type msgs))))

        ;; --- Verify: each organization-deleted event has correct organization-specific payload ---
        (let [m1 (organization-msg organization-1-name)
              m2 (organization-msg organization-2-name)]
          (t/is (some? m1))
          (t/is (some? m2))
          (t/is (= organization-1-id (:organization-id m1)))
          (t/is (= organization-2-id (:organization-id m2)))
          (t/is (= #{(:id organization-1-team-files) (:id organization-1-team-empty)}
                   (set (:teams m1))))
          (t/is (= #{(:id organization-1-team-empty)}
                   (set (:deleted-teams m1))))
          (t/is (= #{(:id organization-2-team-files) (:id organization-2-team-empty)}
                   (set (:teams m2))))
          (t/is (= #{(:id organization-2-team-empty)}
                   (set (:deleted-teams m2)))))))))

(t/deftest get-profile-by-email-success-and-not-found
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true
                                         :fullname "Lookup by Email"})
          ok-out  (th/management-command! {::th/type :get-profile-by-email
                                           ::rpc/profile-id (:id profile)
                                           :email (:email profile)})
          ko-out  (th/management-command! {::th/type :get-profile-by-email
                                           ::rpc/profile-id (:id profile)
                                           :email "not-found@example.com"})]
      (t/is (th/success? ok-out))
      (t/is (= (:id profile) (-> ok-out :result :id)))
      (t/is (= "Lookup by Email" (-> ok-out :result :name)))
      (t/is (nil? (-> ok-out :result :photo-url)))

      (t/is (not (th/success? ko-out)))
      (t/is (= :not-found (th/ex-type (:error ko-out))))
      (t/is (= :profile-not-found (th/ex-code (:error ko-out)))))))

(t/deftest get-profile-by-id-success-and-not-found
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true
                                         :fullname "Lookup by Id"})
          ok-out  (th/management-command! {::th/type :get-profile-by-id
                                           ::rpc/profile-id (:id profile)
                                           :id (:id profile)})
          ko-out  (th/management-command! {::th/type :get-profile-by-id
                                           ::rpc/profile-id (:id profile)
                                           :id (uuid/random)})]
      (t/is (th/success? ok-out))
      (t/is (= (:id profile) (-> ok-out :result :id)))
      (t/is (= "Lookup by Id" (-> ok-out :result :name)))
      (t/is (nil? (-> ok-out :result :photo-url)))

      (t/is (not (th/success? ko-out)))
      (t/is (= :not-found (th/ex-type (:error ko-out))))
      (t/is (= :profile-not-found (th/ex-code (:error ko-out)))))))

(t/deftest get-profiles-by-ids-existing-only-deduped-and-empty
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile-a (th/create-profile* 1 {:is-active true
                                           :fullname "Batch A"})
          profile-b (th/create-profile* 2 {:is-active true
                                           :fullname "Batch B"})
          unknown   (uuid/random)
          params    {::th/type :get-profiles-by-ids
                     ::rpc/profile-id (:id profile-a)}
          out       (th/management-command! (assoc params :ids [(:id profile-a)
                                                                (:id profile-b)
                                                                unknown]))
          dup-out   (th/management-command! (assoc params :ids [(:id profile-a)
                                                                (:id profile-a)]))
          empty-out (th/management-command! (assoc params :ids []))]
      (t/is (th/success? out))
      (t/is (= #{(:id profile-a) (:id profile-b)}
               (set (map :id (:result out)))))
      (t/is (= #{"Batch A" "Batch B"}
               (set (map :name (:result out)))))
      (t/is (every? #(contains? % :email) (:result out)))

      (t/is (th/success? dup-out))
      (t/is (= 1 (count (:result dup-out))))

      (t/is (th/success? empty-out))
      (t/is (= [] (:result empty-out))))))

(t/deftest get-organization-invitations-returns-valid-deduped-by-email
  ;; --- Deferred organization-summary: nil during setup, filled before RPC ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: return nil during profile/team creation,
       ;; then serve the computed organization-summary when the handler queries it ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method _params]
                               (case method
                                 :get-organization-summary @organization-summary-ref
                                 nil))}]

      ;; --- Setup: create profile, teams, and invitation data ---
      (let [profile      (th/create-profile* 1 {:is-active true})
            team-1       (th/create-team* 1 {:profile-id (:id profile)})
            team-2       (th/create-team* 2 {:profile-id (:id profile)})

            ;; --- Data needed by the RPC call ---
            organization-id       (uuid/random)
            organization-summary  {:id organization-id
                                   :teams [{:id (:id team-1)}
                                           {:id (:id team-2)}]}
            params       {::th/type :get-organization-invitations
                          ::rpc/profile-id (:id profile)
                          :organization-id organization-id}
            ;; --- Publish organization-summary so the mock can serve it ---
            _            (reset! organization-summary-ref organization-summary)

            ;; --- Insert invitation records ---
            ;; Same email appears in organization and team invitations; only one should be returned.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :org-id organization-id
                                         :team-id nil
                                         :email-to "dup@example.com"
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "24h")})
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id team-1)
                                         :org-id nil
                                         :email-to "dup@example.com"
                                         :created-by (:id profile)
                                         :role "admin"
                                         :valid-until (ct/in-future "72h")})
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id team-2)
                                         :org-id nil
                                         :email-to "valid@example.com"
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "48h")})
            ;; Expired invitation should be ignored.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :org-id organization-id
                                         :team-id nil
                                         :email-to "expired@example.com"
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-past "1h")})

            ;; --- Exercise: query organization invitations ---
            out          (th/management-command! params)

            ;; --- Extract results ---
            result       (:result out)
            emails       (->> result (map :email) set)
            dedup        (->> result
                              (filter #(= "dup@example.com" (:email %)))
                              first)]

        ;; --- Verify: nitrate was queried for the organization summary ---
        (let [[_ method params'] (:call-args @nitrate-mock)]
          (t/is (= :get-organization-summary method))
          (t/is (= {:organization-id organization-id} params')))

        ;; --- Verify: RPC returns success with deduplicated invitations ---
        (t/is (th/success? out))
        (t/is (= #{"dup@example.com" "valid@example.com"} emails))
        (t/is (= 2 (count result)))
        ;; --- Verify: deduplicated invitation has id/sent-at but no team-specific fields ---
        (t/is (some? (:id dedup)))
        (t/is (some? (:sent-at dedup)))
        (t/is (nil? (:organization-id dedup)))
        (t/is (nil? (:team-id dedup)))
        (t/is (nil? (:role dedup)))
        (t/is (nil? (:valid-until dedup)))))))

(t/deftest get-organization-invitations-includes-organization-level-invitations-when-no-teams
  ;; --- Org-summary has no teams — computable before with-mocks, no deferral needed ---
  (let [organization-id       (uuid/random)
        organization-summary  {:id organization-id :teams []}
        params       {::th/type :get-organization-invitations
                      :organization-id organization-id}]
    (with-mocks
      [;; --- Nitrate mock: return the organization-summary when the handler queries it ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method _params]
                               (case method
                                 :get-organization-summary organization-summary
                                 nil))}]

      ;; --- Setup: create profile and insert an organization-level invitation ---
      (let [profile (th/create-profile* 1 {:is-active true})
            _       (th/db-insert! :team-invitation
                                   {:id (uuid/random)
                                    :org-id organization-id
                                    :team-id nil
                                    :email-to "organization-only@example.com"
                                    :created-by (:id profile)
                                    :role "editor"
                                    :valid-until (ct/in-future "24h")})

            ;; --- Exercise: query organization invitations ---
            out    (th/management-command! (assoc params ::rpc/profile-id (:id profile)))
            result (:result out)]

        ;; --- Verify: nitrate was queried for the organization summary ---
        (let [[_ method params'] (:call-args @nitrate-mock)]
          (t/is (= :get-organization-summary method))
          (t/is (= {:organization-id organization-id} params')))

        ;; --- Verify: the organization-level invitation is returned ---
        (t/is (th/success? out))
        (t/is (= 1 (count result)))
        (t/is (= "organization-only@example.com" (-> result first :email)))
        (t/is (some? (-> result first :sent-at)))))))

(t/deftest get-organization-invitations-returns-existing-profile-data
  ;; --- Org-summary has no teams — computable before with-mocks, no deferral needed ---
  (let [organization-id      (uuid/random)
        organization-summary {:id organization-id :teams []}]
    (with-mocks
      [;; --- Nitrate mock: return the organization-summary when the handler queries it ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method _params]
                               (case method
                                 :get-organization-summary organization-summary
                                 nil))}]

      ;; --- Setup: create profiles, set photo on invited user, insert invitation ---
      (let [profile     (th/create-profile* 1 {:is-active true})
            invited     (th/create-profile* 2 {:is-active true
                                               :fullname "Invited User"})
            photo-id    (uuid/random)
            _           (th/db-insert! :storage-object {:id photo-id
                                                        :backend "assets-fs"})
            _           (th/db-update! :profile {:photo-id photo-id} {:id (:id invited)})
            _           (th/db-insert! :team-invitation
                                       {:id (uuid/random)
                                        :org-id organization-id
                                        :team-id nil
                                        :email-to (:email invited)
                                        :created-by (:id profile)
                                        :role "editor"
                                        :valid-until (ct/in-future "24h")})

            ;; --- Exercise: query organization invitations ---
            out        (th/management-command! {::th/type :get-organization-invitations
                                                ::rpc/profile-id (:id profile)
                                                :organization-id organization-id})
            invitation (-> out :result first)]

        ;; --- Verify: nitrate was queried for the organization summary ---
        (let [[_ method params'] (:call-args @nitrate-mock)]
          (t/is (= :get-organization-summary method))
          (t/is (= {:organization-id organization-id} params')))

        ;; --- Verify: invitation includes the invited user's existing profile data ---
        (t/is (th/success? out))
        (t/is (= "Invited User" (:name invitation)))
        (t/is (some? (:sent-at invitation)))
        (t/is (str/ends-with? (:photo-url invitation)
                              (str "/assets/by-id/" photo-id)))))))

(t/deftest delete-organization-invitations-removes-organization-and-organization-team-invitations-for-email
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)
        target-email    "target@example.com"]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary when handler queries it ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method _params]
                               (case method
                                 :get-organization-summary @organization-summary-ref
                                 nil))}]

      ;; --- Setup: create profile, teams, and invitation data ---
      (let [profile      (th/create-profile* 1 {:is-active true})
            team-1       (th/create-team* 1 {:profile-id (:id profile)})
            team-2       (th/create-team* 2 {:profile-id (:id profile)})
            outside-team (th/create-team* 3 {:profile-id (:id profile)})
            organization-id       (uuid/random)
            organization-summary  {:id organization-id
                                   :teams [{:id (:id team-1)}
                                           {:id (:id team-2)}]}
            ;; --- Publish organization-summary so the mock can serve it ---
            _            (reset! organization-summary-ref organization-summary)

            ;; --- Insert invitation records ---
            ;; Should be deleted: organization-level invitation for same organization+email.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :org-id organization-id
                                         :team-id nil
                                         :email-to target-email
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "24h")})
            ;; Should be deleted: team-level invitation for teams in organization summary.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id team-1)
                                         :org-id nil
                                         :email-to target-email
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-past "1h")})
            ;; Should remain: different email.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id team-2)
                                         :org-id nil
                                         :email-to "other@example.com"
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "24h")})
            ;; Should remain: same email but outside organization scope.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id outside-team)
                                         :org-id nil
                                         :email-to target-email
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "24h")})

            ;; --- Exercise: delete organization invitations for target email ---
            out               (th/management-command! {::th/type :delete-organization-invitations
                                                       ::rpc/profile-id (:id profile)
                                                       :organization-id organization-id
                                                       :email "TARGET@example.com"})
            remaining-target  (th/db-query :team-invitation {:email-to target-email})
            remaining-other   (th/db-query :team-invitation {:email-to "other@example.com"})]

        ;; --- Verify: nitrate was queried for the organization summary ---
        (let [[_ method params'] (:call-args @nitrate-mock)]
          (t/is (= :get-organization-summary method))
          (t/is (= {:organization-id organization-id} params')))

        ;; --- Verify: RPC returns success with no result payload ---
        (t/is (th/success? out))
        (t/is (nil? (:result out)))
        ;; --- Verify: only the outside-team invitation remains for target email ---
        (t/is (= 1 (count remaining-target)))
        (t/is (= (:id outside-team) (:team-id (first remaining-target))))
        ;; --- Verify: other-email invitation is untouched ---
        (t/is (= 1 (count remaining-other)))))))

(t/deftest delete-all-organization-invitations-removes-organization-and-organization-team-invitations
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary when handler queries it ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method _params]
                               (case method
                                 :get-organization-summary @organization-summary-ref
                                 nil))}]

      ;; --- Setup: create profile, teams, and invitation data ---
      (let [profile      (th/create-profile* 1 {:is-active true})
            team-1       (th/create-team* 1 {:profile-id (:id profile)})
            team-2       (th/create-team* 2 {:profile-id (:id profile)})
            outside-team (th/create-team* 3 {:profile-id (:id profile)})
            organization-id       (uuid/random)
            organization-summary  {:id organization-id
                                   :teams [{:id (:id team-1)}
                                           {:id (:id team-2)}]}
            ;; --- Publish organization-summary so the mock can serve it ---
            _            (reset! organization-summary-ref organization-summary)

            ;; --- Insert invitation records ---
            ;; Should be deleted: organization-level invitation.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :org-id organization-id
                                         :team-id nil
                                         :email-to "alice@example.com"
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "24h")})
            ;; Should be deleted: team-level invitation in team-1 (belongs to organization).
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id team-1)
                                         :org-id nil
                                         :email-to "bob@example.com"
                                         :created-by (:id profile)
                                         :role "admin"
                                         :valid-until (ct/in-future "48h")})
            ;; Should be deleted: team-level invitation in team-2 (belongs to organization),
            ;; even if expired.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id team-2)
                                         :org-id nil
                                         :email-to "carol@example.com"
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-past "1h")})
            ;; Should remain: invitation to a team outside the org.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id outside-team)
                                         :org-id nil
                                         :email-to "dan@example.com"
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "24h")})
            ;; Should remain: invitation to a different organization.
            _            (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :org-id (uuid/random)
                                         :team-id nil
                                         :email-to "erin@example.com"
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "24h")})

            ;; --- Exercise: delete all invitations in the organization ---
            out          (th/management-command! {::th/type :delete-all-organization-invitations
                                                  ::rpc/profile-id (:id profile)
                                                  :organization-id organization-id})
            present?     (fn [email] (seq (th/db-query :team-invitation {:email-to email})))]

        ;; --- Verify: the handler's nitrate call was :get-organization-summary with correct params ---
        ;; (The mock also recorded setup-phase calls from add-profile-to-team!,
        ;;  so :call-args reflects the LAST call — which is the handler's.)
        (let [[_ method params'] (:call-args @nitrate-mock)]
          (t/is (= :get-organization-summary method))
          (t/is (= {:organization-id organization-id} params')))

        ;; --- Verify: RPC returns success with no result payload ---
        (t/is (th/success? out))
        (t/is (nil? (:result out)))

        ;; --- Verify: organization-level + team-in-organization invitations are deleted ---
        (t/is (not (present? "alice@example.com")))
        (t/is (not (present? "bob@example.com")))
        (t/is (not (present? "carol@example.com")))

        ;; --- Verify: invitations outside the organization survive ---
        (t/is (present? "dan@example.com"))
        (t/is (present? "erin@example.com"))))))

(t/deftest delete-all-organization-invitations-handles-organization-with-no-teams
  (let [organization-id  (uuid/random)
        params  {::th/type :delete-all-organization-invitations
                 :organization-id organization-id}]
    (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}
                 nitrate-fn {:target 'app.nitrate/call
                             :return (fn [_cfg method _params]
                                       (case method
                                         :get-organization-summary {:id organization-id :teams []}
                                         nil))}]
      (let [profile (th/create-profile* 1 {:is-active true})]


        ;; Org-level invitation should still be deleted.
        (th/db-insert! :team-invitation
                       {:id (uuid/random)
                        :org-id organization-id
                        :team-id nil
                        :email-to "alice@example.com"
                        :created-by (:id profile)
                        :role "editor"
                        :valid-until (ct/in-future "24h")})

        (let [out       (th/management-command! params)
              remaining (th/db-query :team-invitation {:org-id organization-id})]
          (t/is (th/success? out))
          (t/is (nil? (:result out)))
          (t/is (empty? remaining)))))))

(t/deftest exists-organization-team-invitations-for-non-members-reports-invitations-to-delete
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [member1      (th/create-profile* 1 {:is-active true :email "member1@example.com"})
          profile      (th/create-profile* 4 {:is-active true})
          team-1       (th/create-team* 1 {:profile-id (:id profile)})
          team-2       (th/create-team* 2 {:profile-id (:id profile)})
          outside-team (th/create-team* 3 {:profile-id (:id profile)})
          organization-id       (uuid/random)
          base-params  {::th/type :exists-organization-team-invitations-for-non-members
                        ::rpc/profile-id (:id profile)
                        :organization-id organization-id
                        :team-ids [(:id team-1) (:id team-2)]
                        :member-ids [(:id member1)]}
          exist!       (fn [] (-> (th/management-command! base-params)
                                  :result
                                  :exists))]

      (t/is (false? (exist!)))

      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id team-1)
                      :org-id nil
                      :email-to "member1@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})
      (t/is (false? (exist!)))

      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :org-id organization-id
                      :team-id nil
                      :email-to "pending@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})
      (t/is (false? (exist!)))

      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id outside-team)
                      :org-id nil
                      :email-to "outsider@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})
      (t/is (false? (exist!)))

      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id team-2)
                      :org-id nil
                      :email-to "orphan@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})
      (t/is (true? (exist!))))))

(t/deftest count-organization-team-invitations-for-non-members-counts-pending-per-team
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [member       (th/create-profile* 1 {:is-active true :email "member1@example.com"})
          profile      (th/create-profile* 2 {:is-active true})
          team-1       (th/create-team* 1 {:profile-id (:id profile)})
          team-2       (th/create-team* 2 {:profile-id (:id profile)})
          team-3       (th/create-team* 3 {:profile-id (:id profile)})
          outside-team (th/create-team* 4 {:profile-id (:id profile)})
          invite       (fn [team email valid-until]
                         (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id team)
                                         :org-id nil
                                         :email-to email
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until valid-until}))]

      (invite team-1 "member1@example.com" (ct/in-future "24h"))
      (invite team-1 "outsider-a@example.com" (ct/in-future "24h"))
      (invite team-1 "outsider-b@example.com" (ct/in-future "24h"))
      (invite team-2 "outsider-c@example.com" (ct/in-future "24h"))
      (invite team-2 "expired@example.com" (ct/in-past "1h"))
      (invite outside-team "outsider-d@example.com" (ct/in-future "24h"))

      (let [out (th/management-command!
                 {::th/type :count-organization-team-invitations-for-non-members
                  ::rpc/profile-id (:id profile)
                  :team-ids [(:id team-1) (:id team-2) (:id team-3)]
                  :member-ids [(:id member)]})]
        (t/is (th/success? out))
        (t/is (= {(:id team-1) 2
                  (:id team-2) 1}
                 (->> (:result out)
                      (into {} (map (juxt :team-id :count))))))))))

(t/deftest count-organization-team-invitations-for-non-members-handles-empty-lists
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile      (th/create-profile* 1 {:is-active true})
          deleted      (th/create-profile* 2 {:is-active true :email "deleted@example.com"})
          _            (th/db-update! :profile
                                      {:deleted-at (ct/now)}
                                      {:id (:id deleted)})
          team-1       (th/create-team* 1 {:profile-id (:id profile)})
          team-2       (th/create-team* 2 {:profile-id (:id profile)})
          invite       (fn [team email]
                         (th/db-insert! :team-invitation
                                        {:id (uuid/random)
                                         :team-id (:id team)
                                         :org-id nil
                                         :email-to email
                                         :created-by (:id profile)
                                         :role "editor"
                                         :valid-until (ct/in-future "24h")}))
          count!       (fn [team-ids member-ids]
                         (let [out (th/management-command!
                                    {::th/type :count-organization-team-invitations-for-non-members
                                     ::rpc/profile-id (:id profile)
                                     :team-ids team-ids
                                     :member-ids member-ids})]
                           (t/is (th/success? out))
                           (into {} (map (juxt :team-id :count)) (:result out))))
          all-pending  {(:id team-1) 2
                        (:id team-2) 1}]

      (invite team-1 "deleted@example.com")
      (invite team-1 "outsider-a@example.com")
      (invite team-2 "outsider-b@example.com")

      (t/testing "no team ids give no counts"
        (t/is (= {} (count! [] [])))
        (t/is (= {} (count! [] [(:id profile)]))))

      (t/testing "no member ids count every pending invitation"
        (t/is (= all-pending
                 (count! [(:id team-1) (:id team-2)] []))))

      (t/testing "member ids without an email count every pending invitation"
        (t/is (= all-pending
                 (count! [(:id team-1) (:id team-2)]
                         [(:id deleted) (uuid/random)])))))))

(t/deftest delete-organization-team-invitations-for-non-members-removes-non-member-invitations
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [member1     (th/create-profile* 1 {:is-active true :email "member1@example.com"})
          profile     (th/create-profile* 4 {:is-active true})
          team-1      (th/create-team* 1 {:profile-id (:id profile)})
          team-2      (th/create-team* 2 {:profile-id (:id profile)})
          outside-team (th/create-team* 3 {:profile-id (:id profile)})
          organization-id      (uuid/random)
          params      {::th/type :delete-organization-team-invitations-for-non-members
                       ::rpc/profile-id (:id profile)
                       :organization-id organization-id
                       :team-ids [(:id team-1) (:id team-2)]
                       :member-ids [(:id member1)]}]

      ;; Should remain: member1 is an organization member.
      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id team-1)
                      :org-id nil
                      :email-to "member1@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})

      ;; Org-level invitation remains (out of team cleanup scope).
      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :org-id organization-id
                      :team-id nil
                      :email-to "pending@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})

      ;; Should be deleted: team invitation for non-member
      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id team-2)
                      :org-id nil
                      :email-to "pending@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})

      ;; Should be deleted: orphaned invitation
      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id team-2)
                      :org-id nil
                      :email-to "orphan@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})

      ;; Should be deleted: expired invitation.
      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id team-1)
                      :org-id nil
                      :email-to "expired@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-past "1h")})

      ;; Should remain: outside organization scope.
      (th/db-insert! :team-invitation
                     {:id (uuid/random)
                      :team-id (:id outside-team)
                      :org-id nil
                      :email-to "outsider@example.com"
                      :created-by (:id profile)
                      :role "editor"
                      :valid-until (ct/in-future "24h")})

      (let [out     (th/management-command! params)]

        (t/is (th/success? out))
        (t/is (nil? (:result out)))

        ;; Verify remaining invitations.
        (t/is (= 1 (count (th/db-query :team-invitation {:email-to "member1@example.com"}))))
        (t/is (= 1 (count (th/db-query :team-invitation {:email-to "pending@example.com"}))))
        (t/is (= 0 (count (th/db-query :team-invitation {:email-to "orphan@example.com"}))))
        (t/is (= 0 (count (th/db-query :team-invitation {:email-to "expired@example.com"}))))
        (t/is (= 1 (count (th/db-query :team-invitation {:email-to "outsider@example.com"}))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Tests: remove-from-organization
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- make-organization-summary
  [& {:keys [organization-id organization-name owner-id your-penpot-teams organization-teams]
      :or   {your-penpot-teams [] organization-teams []}}]
  {:id       organization-id
   :name     organization-name
   :owner-id owner-id
   :teams    (into
              (mapv (fn [id] {:id id :is-your-penpot true}) your-penpot-teams)
              (mapv (fn [id] {:id id :is-your-penpot false}) organization-teams))})

(defn- nitrate-call-mock
  ([organization-summary]
   (nitrate-call-mock organization-summary nil))
  ([organization-summary remove-profile-params]
   (fn [_cfg method params]
     (case method
       :get-organization-summary organization-summary
       :get-organization-membership {:organization-id (:id organization-summary)
                                     :is-member true}
       :remove-profile-from-organization (when remove-profile-params
                                           (reset! remove-profile-params params))
       :get-team-organization-viewers []
       nil))))

(t/deftest remove-from-organization-happy-path-no-extra-teams
  ;; User is only in its default team (which has files); it should be
  ;; kept, renamed and unset as default.  A notification must be sent.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref      (atom nil)
        remove-profile-params (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref remove-profile-params) args))}
       ;; --- Message bus mock: capture published events ---
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      ;; --- Setup: create profiles, team with files, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            organization-team         (th/create-team* 1 {:profile-id (:id user)})
            project          (th/create-project* 1 {:profile-id (:id user)
                                                    :team-id (:id organization-team)})
            _                (th/create-file* 1 {:profile-id (:id user)
                                                 :project-id (:id project)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: remove the user from the organization ---
            out              (th/management-command!
                              {::th/type           :remove-from-organization
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :organization-name  "Acme Org"
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: nitrate was called (via nitrate-call-mock delegating) ---
        (t/is (:called? @nitrate-mock))

        ;; --- Verify: RPC returns success with no result payload ---
        (t/is (th/success? out))
        (t/is (nil? (:result out)))
        (t/is (= (:id organization-owner)
                 (:user-who-delete-member @remove-profile-params)))
        (t/is (= "organization-owner"
                 (:deleted-by-role @remove-profile-params)))

        ;; --- Verify: default team preserved, renamed and unset as default ---
        (let [team (th/db-get :team {:id (:id organization-team)})]
          (t/is (false? (:is-default team)))
          (t/is (str/starts-with? (:name team) "[Acme Org] ")))

        ;; --- Verify: exactly one notification sent to the user ---
        (t/is (:called? @mbus-mock))
        (let [msg (apply hash-map (rest (:call-args @mbus-mock)))]
          (t/is (= :user-organization-change (:type (:message msg))))
          (t/is (= (:id user) (:topic msg)))
          (t/is (= organization-id (:organization-id (:message msg))))
          (t/is (= "Acme Org" (:organization-name (:message msg))))
          (t/is (= "dashboard.user-no-longer-belong-organization" (:notification (:message msg)))))))))

(t/deftest remove-from-organization-deletes-empty-default-team
  ;; When the default team has no files it should be soft-deleted.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref       (atom nil)
        remove-profile-params (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref remove-profile-params) args))}
       ;; --- Message bus mock: swallow notifications ---
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      ;; --- Setup: create profiles, empty default team, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            organization-team         (th/create-team* 2 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: remove the user from the organization ---
            out              (th/management-command!
                              {::th/type           :remove-from-organization
                               ::rpc/profile-id    uuid/zero
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :organization-name  "Acme Org"
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: RPC returns success ---
        (t/is (th/success? out))
        (t/is (nil? (:user-who-delete-member @remove-profile-params)))
        (t/is (nil? (:deleted-by-role @remove-profile-params)))
        ;; --- Verify: empty default team is soft-deleted ---
        (let [team (th/db-get :team {:id (:id organization-team)} {::db/remove-deleted false})]
          (t/is (some? (:deleted-at team))))))))

(t/deftest remove-from-organization-deletes-sole-owner-team
  ;; When the user is the sole member of an organization team it should be deleted.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref) args))}
       ;; --- Message bus mock: swallow notifications ---
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      ;; --- Setup: create profiles, teams, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            extra-team       (th/create-team* 3 {:profile-id (:id user)})
            organization-team         (th/create-team* 99 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [(:id extra-team)])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: remove the user from the organization ---
            out              (th/management-command!
                              {::th/type           :remove-from-organization
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :organization-name  "Acme Org"
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: RPC returns success ---
        (t/is (th/success? out))
        ;; --- Verify: extra team (sole-owner team) is deleted ---
        (let [team (th/db-get :team {:id (:id extra-team)} {::db/remove-deleted false})]
          (t/is (some? (:deleted-at team))))))))

(t/deftest remove-from-organization-transfers-ownership-of-multi-member-team
  ;; When the user owns a team that has another non-owner member, ownership
  ;; is transferred to that member by the endpoint automatically.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref) args))}
       ;; --- Message bus mock: swallow notifications ---
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      ;; --- Setup: create profiles, teams, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            candidate        (th/create-profile* 3 {:is-active true})
            extra-team       (th/create-team* 4 {:profile-id (:id user)})
            _                (th/create-team-role* {:team-id    (:id extra-team)
                                                    :profile-id (:id candidate)
                                                    :role       :editor})
            organization-team         (th/create-team* 99 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [(:id extra-team)])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: remove the user from the organization ---
            out              (th/management-command!
                              {::th/type           :remove-from-organization
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :organization-name  "Acme Org"
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: RPC returns success ---
        (t/is (th/success? out))
        ;; --- Verify: user no longer a member of extra-team ---
        (let [rel (th/db-get :team-profile-rel {:team-id (:id extra-team) :profile-id (:id user)})]
          (t/is (nil? rel)))
        ;; --- Verify: candidate promoted to owner ---
        (let [rel (th/db-get :team-profile-rel {:team-id (:id extra-team) :profile-id (:id candidate)})]
          (t/is (true? (:is-owner rel))))))))

(t/deftest remove-from-organization-never-gives-the-team-to-an-organization-viewer
  ;; The member who joined first is a Viewer of the organization: the team
  ;; goes to the editor instead.
  (let [organization-summary-ref (atom nil)
        viewer-ids-ref           (atom #{})]
    (with-mocks
      [nitrate-mock {:target 'app.nitrate/call
                     :return (fn [cfg method params]
                               (if (= method :get-team-organization-viewers)
                                 (vec @viewer-ids-ref)
                                 ((nitrate-call-mock @organization-summary-ref) cfg method params)))}
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      (let [organization-owner (th/create-profile* 1 {:is-active true})
            user               (th/create-profile* 2 {:is-active true})
            viewer             (th/create-profile* 3 {:is-active true})
            editor             (th/create-profile* 4 {:is-active true})
            extra-team         (th/create-team* 4 {:profile-id (:id user)})
            _                  (th/create-team-role* {:team-id    (:id extra-team)
                                                      :profile-id (:id viewer)
                                                      :role       :viewer})
            _                  (th/create-team-role* {:team-id    (:id extra-team)
                                                      :profile-id (:id editor)
                                                      :role       :editor})
            organization-team  (th/create-team* 99 {:profile-id (:id user)})
            organization-id    (uuid/random)
            _                  (reset! viewer-ids-ref #{(:id viewer)})
            _                  (reset! organization-summary-ref
                                       (make-organization-summary
                                        :organization-id   organization-id
                                        :organization-name "Acme Org"
                                        :owner-id          (:id organization-owner)
                                        :your-penpot-teams [(:id organization-team)]
                                        :organization-teams [(:id extra-team)]))
            out                (th/management-command!
                                {::th/type           :remove-from-organization
                                 ::rpc/profile-id    (:id organization-owner)
                                 :profile-id         (:id user)
                                 :organization-id    organization-id
                                 :organization-name  "Acme Org"
                                 :default-team-id    (:id organization-team)})]

        (t/is (th/success? out))
        (t/is (true? (:is-owner (th/db-get :team-profile-rel {:team-id (:id extra-team)
                                                              :profile-id (:id editor)}))))
        (t/is (false? (:is-owner (th/db-get :team-profile-rel {:team-id (:id extra-team)
                                                               :profile-id (:id viewer)}))))))))

(t/deftest remove-from-organization-exits-non-owned-team
  ;; When the user is a non-owner member of an organization team, they simply leave.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref) args))}
       ;; --- Message bus mock: swallow notifications ---
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      ;; --- Setup: create profiles, teams, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            extra-team       (th/create-team* 5 {:profile-id (:id organization-owner)})
            _                (th/create-team-role* {:team-id    (:id extra-team)
                                                    :profile-id (:id user)
                                                    :role       :editor})
            organization-team         (th/create-team* 99 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [(:id extra-team)])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: remove the user from the organization ---
            out              (th/management-command!
                              {::th/type           :remove-from-organization
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :organization-name  "Acme Org"
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: RPC returns success ---
        (t/is (th/success? out))
        ;; --- Verify: user no longer a member of extra-team ---
        (let [rel (th/db-get :team-profile-rel {:team-id (:id extra-team) :profile-id (:id user)})]
          (t/is (nil? rel)))
        ;; --- Verify: team still exists for the owner ---
        (let [team (th/db-get :team {:id (:id extra-team)})]
          (t/is (some? team)))))))

(t/deftest remove-from-organization-gives-the-team-to-the-organization-owner
  ;; Every other member of the team is a Viewer of the organization:
  ;; nobody of them can own it, so the organization owner takes it over
  ;; and joins it.
  (let [organization-summary-ref (atom nil)
        viewer-ids-ref           (atom #{})]
    (with-mocks
      [nitrate-mock {:target 'app.nitrate/call
                     :return (fn [cfg method params]
                               (if (= method :get-team-organization-viewers)
                                 (vec @viewer-ids-ref)
                                 ((nitrate-call-mock @organization-summary-ref) cfg method params)))}
       mbus-mock   {:target 'app.msgbus/pub! :return nil}]

      (let [organization-owner (th/create-profile* 1 {:is-active true})
            user               (th/create-profile* 2 {:is-active true})
            viewer             (th/create-profile* 3 {:is-active true})
            extra-team         (th/create-team* 6 {:profile-id (:id user)})
            _                  (th/create-team-role* {:team-id    (:id extra-team)
                                                      :profile-id (:id viewer)
                                                      :role       :viewer})
            organization-team  (th/create-team* 99 {:profile-id (:id user)})
            organization-id    (uuid/random)
            _                  (reset! viewer-ids-ref #{(:id viewer)})
            _                  (reset! organization-summary-ref
                                       (make-organization-summary
                                        :organization-id   organization-id
                                        :organization-name "Acme Org"
                                        :owner-id          (:id organization-owner)
                                        :your-penpot-teams [(:id organization-team)]
                                        :organization-teams [(:id extra-team)]))
            out                (th/management-command!
                                {::th/type           :remove-from-organization
                                 ::rpc/profile-id    (:id organization-owner)
                                 :profile-id         (:id user)
                                 :organization-id    organization-id
                                 :organization-name  "Acme Org"
                                 :default-team-id    (:id organization-team)})]

        (t/is (th/success? out))
        (t/is (true? (:is-owner (th/db-get :team-profile-rel {:team-id (:id extra-team)
                                                              :profile-id (:id organization-owner)}))))
        (t/is (false? (:is-owner (th/db-get :team-profile-rel {:team-id (:id extra-team)
                                                               :profile-id (:id viewer)}))))
        (t/is (nil? (th/db-get :team-profile-rel {:team-id (:id extra-team)
                                                  :profile-id (:id user)})))))))

;; Tests: get-remove-from-organization-summary
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(t/deftest get-remove-from-organization-summary-no-extra-teams
  ;; User only has a default team — nothing to delete/transfer/exit.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref) args))}]

      ;; --- Setup: create profiles, team, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            organization-team         (th/create-team* 1 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: get the summary ---
            out              (th/management-command!
                              {::th/type           :get-remove-from-organization-summary
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: RPC returns success with all-zero summary ---
        (t/is (th/success? out))
        (t/is (= {:teams-to-delete   0
                  :teams-to-transfer 0
                  :teams-to-exit     0
                  :teams-to-detach   0}
                 (:result out)))))))

(t/deftest get-remove-from-organization-summary-with-teams-to-delete
  ;; User owns a sole-member extra organization team → 1 to delete.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref) args))}]

      ;; --- Setup: create profiles, teams, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            extra-team       (th/create-team* 3 {:profile-id (:id user)})
            organization-team         (th/create-team* 99 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [(:id extra-team)])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: get the summary ---
            out              (th/management-command!
                              {::th/type           :get-remove-from-organization-summary
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: RPC returns success with 1 team to delete ---
        (t/is (th/success? out))
        (t/is (= {:teams-to-delete   1
                  :teams-to-transfer 0
                  :teams-to-exit     0
                  :teams-to-detach   0}
                 (:result out)))))))

(t/deftest get-remove-from-organization-summary-with-teams-to-transfer
  ;; User owns a multi-member extra organization team → 1 to transfer.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref) args))}]

      ;; --- Setup: create profiles, teams, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            candidate        (th/create-profile* 3 {:is-active true})
            extra-team       (th/create-team* 4 {:profile-id (:id user)})
            _                (th/create-team-role* {:team-id    (:id extra-team)
                                                    :profile-id (:id candidate)
                                                    :role       :editor})
            organization-team         (th/create-team* 99 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [(:id extra-team)])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: get the summary ---
            out              (th/management-command!
                              {::th/type           :get-remove-from-organization-summary
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: RPC returns success with 1 team to transfer ---
        (t/is (th/success? out))
        (t/is (= {:teams-to-delete   0
                  :teams-to-transfer 1
                  :teams-to-exit     0
                  :teams-to-detach   0}
                 (:result out)))))))

(t/deftest get-remove-from-organization-summary-with-teams-to-exit
  ;; User is a non-owner member of an organization team → 1 to exit.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref) args))}]

      ;; --- Setup: create profiles, teams, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            extra-team       (th/create-team* 5 {:profile-id (:id organization-owner)})
            _                (th/create-team-role* {:team-id    (:id extra-team)
                                                    :profile-id (:id user)
                                                    :role       :editor})
            organization-team         (th/create-team* 99 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [(:id extra-team)])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: get the summary ---
            out              (th/management-command!
                              {::th/type           :get-remove-from-organization-summary
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: RPC returns success with 1 team to exit ---
        (t/is (th/success? out))
        (t/is (= {:teams-to-delete   0
                  :teams-to-transfer 0
                  :teams-to-exit     1
                  :teams-to-detach   0}
                 (:result out)))))))

(t/deftest get-remove-from-organization-summary-does-not-mutate
  ;; Calling the summary endpoint must not modify any teams.
  ;; --- Deferred organization-summary: depends on team IDs from setup ---
  (let [organization-summary-ref (atom nil)]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve organization-summary once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [& args]
                               (apply (nitrate-call-mock @organization-summary-ref) args))}]

      ;; --- Setup: create profiles, teams, organization-summary ---
      (let [organization-owner        (th/create-profile* 1 {:is-active true})
            user             (th/create-profile* 2 {:is-active true})
            extra-team       (th/create-team* 6 {:profile-id (:id user)})
            organization-team         (th/create-team* 99 {:profile-id (:id user)})
            organization-id  (uuid/random)
            organization-summary      (make-organization-summary
                                       :organization-id   organization-id
                                       :organization-name "Acme Org"
                                       :owner-id          (:id organization-owner)
                                       :your-penpot-teams [(:id organization-team)]
                                       :organization-teams         [(:id extra-team)])
            ;; --- Publish organization-summary so the mock can serve it ---
            _                (reset! organization-summary-ref organization-summary)

            ;; --- Exercise: call the summary endpoint ---
            _                (th/management-command!
                              {::th/type           :get-remove-from-organization-summary
                               ::rpc/profile-id    (:id organization-owner)
                               :profile-id         (:id user)
                               :organization-id    organization-id
                               :default-team-id    (:id organization-team)})]

        ;; --- Verify: both teams still exist and are undeleted ---
        (let [t1 (th/db-get :team {:id (:id organization-team)})]
          (t/is (some? t1))
          (t/is (nil? (:deleted-at t1))))
        (let [t2 (th/db-get :team {:id (:id extra-team)})]
          (t/is (some? t2))
          (t/is (nil? (:deleted-at t2))))
        ;; --- Verify: user is still a member of both teams ---
        (let [rel1 (th/db-get :team-profile-rel {:team-id (:id organization-team) :profile-id (:id user)})]
          (t/is (some? rel1)))
        (let [rel2 (th/db-get :team-profile-rel {:team-id (:id extra-team) :profile-id (:id user)})]
          (t/is (some? rel2)))))))

(t/deftest notify-organization-sso-change-sends-setup-sso-email-once-per-recipient
  ;; --- Deferred mock data: depends on profile/team IDs from setup ---
  (let [mock-data-ref (atom nil)
        sent          (atom [])]
    (with-mocks
      [;; --- Nitrate mock: nil during setup, serve data once available ---
       nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method _params]
                               (if-let [data @mock-data-ref]
                                 (let [{:keys [owner-id member-id organization-summary]} data]
                                   (case method
                                     :get-organization-members [owner-id member-id]
                                     :get-organization-summary organization-summary
                                     nil))
                                 nil))}
       ;; --- Email mock: capture sent emails ---
       email-mock  {:target 'app.email/send-template
                    :return (fn [_cfg params] (swap! sent conj params) nil)}]

      ;; --- Setup: create profiles, team, organization-summary ---
      (let [owner       (th/create-profile* 1 {:is-active true :fullname "Owner"})
            member      (th/create-profile* 2 {:is-active true
                                               :fullname "Member"
                                               :email "member@example.com"})
            invited     (th/create-profile* 3 {:is-active true
                                               :fullname "Invited User"
                                               :email "invited@example.com"})
            organization-id      (uuid/random)
            organization-name    "Acme Inc"
            team        (th/create-team* 1 {:profile-id (:id owner)})
            organization-summary {:id organization-id
                                  :name organization-name
                                  :teams [{:id (:id team)}]}
            params      {::th/type :notify-organization-sso-change
                         :organization-id organization-id
                         :updated-props false
                         :announce-activation true}]

        ;; --- Setup: insert invitations ---
        ;; Member also has a pending invitation: should still receive only one email.
        (th/db-insert! :team-invitation
                       {:id (uuid/random)
                        :org-id organization-id
                        :team-id nil
                        :email-to (:email member)
                        :created-by (:id owner)
                        :role "editor"
                        :valid-until (ct/in-future "24h")})

        (th/db-insert! :team-invitation
                       {:id (uuid/random)
                        :team-id (:id team)
                        :org-id nil
                        :email-to (:email invited)
                        :created-by (:id owner)
                        :role "editor"
                        :valid-until (ct/in-future "48h")})

        ;; --- Invite without an existing profile ---
        (th/db-insert! :team-invitation
                       {:id (uuid/random)
                        :team-id (:id team)
                        :org-id nil
                        :email-to "external@example.com"
                        :created-by (:id owner)
                        :role "editor"
                        :valid-until (ct/in-future "72h")})

        ;; --- Publish mock data so the mock can serve it ---
        (reset! mock-data-ref {:owner-id (:id owner)
                               :member-id (:id member)
                               :organization-summary organization-summary})

        ;; --- Exercise: notify SSO change ---
        (th/management-command! params)

        ;; --- Verify: 4 emails sent to correct recipients ---
        (let [emails (->> @sent (map :to) set)]
          (t/is (= 4 (count @sent)))
          (t/is (= #{"member@example.com"
                     (:email owner)
                     "invited@example.com"
                     "external@example.com"}
                   emails))
          (doseq [email-params @sent]
            (t/is (= organization-name (:organization-name email-params)))
            (t/is (= "organization-setup-sso" (::eml/template email-params)))))))))

(t/deftest notify-organization-sso-change-skips-email-when-not-active
  (let [sent   (atom [])
        params {::th/type :notify-organization-sso-change
                :organization-id (uuid/random)
                :updated-props false
                :announce-activation false}]
    (with-redefs [eml/send-template (fn [_cfg params] (swap! sent conj params))]
      (th/management-command! params))
    (t/is (empty? @sent))))

(t/deftest send-organization-setup-sso-emails-for-team-emails-people-new-to-the-organization
  (let [sent (atom [])]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-sso {:active true}
                                           :get-organization-summary {:name "Acme Inc"}
                                           nil))}
                 email-mock  {:target 'app.email/send-template
                              :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [owner           (th/create-profile* 1 {:is-active true})
            existing-member (th/create-profile* 2 {:is-active true
                                                   :email "existing@example.com"})
            new-member      (th/create-profile* 3 {:is-active true
                                                   :email "new@example.com"})
            team            (th/create-team* 1 {:profile-id (:id owner)})
            _               (th/create-team-role* {:team-id (:id team)
                                                   :profile-id (:id existing-member)
                                                   :role :editor})
            _               (th/create-team-role* {:team-id (:id team)
                                                   :profile-id (:id new-member)
                                                   :role :editor})
            _               (th/db-insert! :team-invitation
                                           {:id (uuid/random)
                                            :team-id (:id team)
                                            :org-id nil
                                            :email-to "external@example.com"
                                            :created-by (:id owner)
                                            :role "editor"
                                            :valid-until (ct/in-future "24h")})
            out             (th/management-command!
                             {::th/type :send-organization-setup-sso-emails-for-team
                              :organization-id (uuid/random)
                              :team-id (:id team)
                              :organization-member-ids [(:id owner) (:id existing-member)]})]

        (t/is (th/success? out))
        (t/is (= #{"new@example.com" "external@example.com"}
                 (->> @sent (map :to) set)))
        (t/is (every? #(= "Acme Inc" (:organization-name %)) @sent))))))

(t/deftest send-organization-setup-sso-emails-for-team-skips-email-when-sso-is-not-active
  (let [sent (atom [])]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-sso {:active false}
                                           nil))}
                 email-mock  {:target 'app.email/send-template
                              :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [owner      (th/create-profile* 1 {:is-active true})
            new-member (th/create-profile* 2 {:is-active true})
            team       (th/create-team* 1 {:profile-id (:id owner)})
            _          (th/create-team-role* {:team-id (:id team)
                                              :profile-id (:id new-member)
                                              :role :editor})
            out        (th/management-command!
                        {::th/type :send-organization-setup-sso-emails-for-team
                         :organization-id (uuid/random)
                         :team-id (:id team)
                         :organization-member-ids [(:id owner)]})]

        (t/is (th/success? out))
        (t/is (empty? @sent))))))

(t/deftest notify-organization-sso-change-leaves-out-sso-exceptions
  (let [mock-data-ref (atom nil)
        sent          (atom [])]
    (with-mocks
      [nitrate-mock {:target 'app.nitrate/call
                     :return (fn [_cfg method _params]
                               (if-let [{:keys [owner-id member-id organization-summary]} @mock-data-ref]
                                 (case method
                                   :get-organization-members        [owner-id member-id]
                                   :get-organization-summary        organization-summary
                                   ;; The member is listed by profile and the
                                   ;; invitee by email, in another case.
                                   :get-organization-sso-exceptions {:profile-ids [member-id]
                                                                     :emails ["External@Example.com"]}
                                   nil)
                                 nil))}
       email-mock  {:target 'app.email/send-template
                    :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [owner           (th/create-profile* 1 {:is-active true})
            member          (th/create-profile* 2 {:is-active true
                                                   :email "member@example.com"})
            team            (th/create-team* 1 {:profile-id (:id owner)})
            organization-id (uuid/random)]
        (th/db-insert! :team-invitation
                       {:id (uuid/random)
                        :team-id (:id team)
                        :org-id nil
                        :email-to "external@example.com"
                        :created-by (:id owner)
                        :role "editor"
                        :valid-until (ct/in-future "24h")})
        (th/db-insert! :team-invitation
                       {:id (uuid/random)
                        :team-id (:id team)
                        :org-id nil
                        :email-to "other@example.com"
                        :created-by (:id owner)
                        :role "editor"
                        :valid-until (ct/in-future "24h")})
        (reset! mock-data-ref {:owner-id (:id owner)
                               :member-id (:id member)
                               :organization-summary {:id organization-id
                                                      :name "Acme Inc"
                                                      :teams [{:id (:id team)}]}})

        (th/management-command! {::th/type :notify-organization-sso-change
                                 :organization-id organization-id
                                 :updated-props false
                                 :announce-activation true})

        (t/is (= #{(:email owner) "other@example.com"}
                 (->> @sent (map :to) set)))
        (t/is (= 2 (count @sent)))))))

(t/deftest send-organization-setup-sso-emails-for-team-leaves-out-sso-exceptions
  (let [sent       (atom [])
        listed-ref (atom nil)]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-sso            {:active true}
                                           :get-organization-summary        {:name "Acme Inc"}
                                           :get-organization-sso-exceptions {:profile-ids [@listed-ref]
                                                                             :emails []}
                                           nil))}
                 email-mock  {:target 'app.email/send-template
                              :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [owner      (th/create-profile* 1 {:is-active true})
            listed     (th/create-profile* 2 {:is-active true
                                              :email "listed@example.com"})
            new-member (th/create-profile* 3 {:is-active true
                                              :email "new@example.com"})
            team       (th/create-team* 1 {:profile-id (:id owner)})
            _          (th/create-team-role* {:team-id (:id team)
                                              :profile-id (:id listed)
                                              :role :editor})
            _          (th/create-team-role* {:team-id (:id team)
                                              :profile-id (:id new-member)
                                              :role :editor})
            _          (reset! listed-ref (:id listed))
            out        (th/management-command!
                        {::th/type :send-organization-setup-sso-emails-for-team
                         :organization-id (uuid/random)
                         :team-id (:id team)
                         :organization-member-ids [(:id owner)]})]

        (t/is (th/success? out))
        (t/is (= ["new@example.com"] (map :to @sent)))))))

(t/deftest notify-organization-sso-exception-removed-emails-the-person-while-sso-is-active
  (let [sent (atom [])]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-sso     {:active true}
                                           :get-organization-summary {:name "Acme Inc"}
                                           nil))}
                 email-mock  {:target 'app.email/send-template
                              :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [profile (th/create-profile* 1 {:is-active true
                                           :email "removed@example.com"})
            out     (th/management-command!
                     {::th/type :notify-organization-sso-exception-removed
                      :organization-id (uuid/random)
                      :profile-id (:id profile)
                      :email "removed@example.com"})]
        (t/is (th/success? out))
        (t/is (= [{:to "removed@example.com"
                   :organization-name "Acme Inc"
                   ::eml/template "organization-setup-sso"}]
                 (map #(select-keys % [:to :organization-name ::eml/template]) @sent)))))))

(t/deftest notify-organization-sso-exception-removed-emails-a-member-sent-without-email
  (let [sent (atom [])]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-sso     {:active true}
                                           :get-organization-summary {:name "Acme Inc"}
                                           nil))}
                 email-mock  {:target 'app.email/send-template
                              :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [profile (th/create-profile* 1 {:is-active true
                                           :email "member@example.com"})
            out     (th/management-command!
                     {::th/type :notify-organization-sso-exception-removed
                      :organization-id (uuid/random)
                      :profile-id (:id profile)})]
        (t/is (th/success? out))
        (t/is (= ["member@example.com"] (map :to @sent)))))))

(t/deftest notify-organization-sso-exception-removed-skips-email-for-a-deleted-member
  (let [sent (atom [])]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-sso     {:active true}
                                           :get-organization-summary {:name "Acme Inc"}
                                           nil))}
                 email-mock  {:target 'app.email/send-template
                              :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [profile (th/create-profile* 1 {:is-active true
                                           :email "deleted@example.com"})
            _       (th/db-update! :profile {:deleted-at (ct/now)} {:id (:id profile)})
            out     (th/management-command!
                     {::th/type :notify-organization-sso-exception-removed
                      :organization-id (uuid/random)
                      :profile-id (:id profile)})]
        (t/is (th/success? out))
        (t/is (empty? @sent))))))

(t/deftest notify-organization-sso-exception-removed-emails-a-pending-invitee
  (let [sent (atom [])]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-sso     {:active true}
                                           :get-organization-summary {:name "Acme Inc"}
                                           nil))}
                 email-mock  {:target 'app.email/send-template
                              :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [out (th/management-command!
                 {::th/type :notify-organization-sso-exception-removed
                  :organization-id (uuid/random)
                  :email "invitee@example.com"})]
        (t/is (th/success? out))
        (t/is (= ["invitee@example.com"] (map :to @sent)))))))

(t/deftest notify-organization-sso-exception-removed-skips-email-when-sso-is-not-active
  (let [sent (atom [])]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg method _params]
                                         (case method
                                           :get-organization-sso {:active false}
                                           nil))}
                 email-mock  {:target 'app.email/send-template
                              :return (fn [_cfg params] (swap! sent conj params) nil)}]
      (let [out (th/management-command!
                 {::th/type :notify-organization-sso-exception-removed
                  :organization-id (uuid/random)
                  :email "removed@example.com"})]
        (t/is (th/success? out))
        (t/is (empty? @sent))))))

(t/deftest notify-organization-sso-exception-removed-requires-the-person
  (let [out (th/management-command!
             {::th/type :notify-organization-sso-exception-removed
              :organization-id (uuid/random)})]
    (t/is (not (th/success? out)))
    (t/is (th/ex-of-code? (:error out) :params-validation))))

(t/deftest check-organization-sso-returns-valid-true
  (let [organization-id (uuid/random)
        out             (with-redefs [ssrf/safe-url? (constantly true)
                                      oidc/is-organization-sso-config-valid? (constantly true)]
                          (th/management-command!
                           {::th/type :check-organization-sso
                            :organization-id organization-id
                            :client-id "test-client"
                            :client-secret "test-secret"
                            :issuer "https://idp.example.com"}))]
    (t/is (th/success? out))
    (t/is (true? (-> out :result :valid)))))

(t/deftest check-organization-sso-returns-valid-false-on-invalid-config
  (let [out (th/management-command!
             {::th/type :check-organization-sso
              :organization-id (uuid/random)
              :client-id "test-client"
              :client-secret "test-secret"})]
    (t/is (th/success? out))
    (t/is (false? (-> out :result :valid)))))

(t/deftest check-organization-sso-passes-issuer-to-validation
  (let [organization-id (uuid/random)
        out             (with-redefs [ssrf/safe-url? (constantly true)
                                      oidc/is-organization-sso-config-valid?
                                      (fn [_cfg sso]
                                        (and (= "test-client" (:client-id sso))
                                             (= "https://idp.example.com/" (:issuer sso))))]
                          (th/management-command!
                           {::th/type :check-organization-sso
                            :organization-id organization-id
                            :client-id "test-client"
                            :client-secret "test-secret"
                            :issuer "https://idp.example.com/"}))]
    (t/is (th/success? out))
    (t/is (true? (-> out :result :valid)))))

(t/deftest check-organization-sso-returns-valid-false-on-ssrf-blocked-issuer
  (t/testing "an SSRF-blocked issuer must not reach the OIDC validation flow"
    (let [called? (atom false)
          out     (with-redefs [oidc/is-organization-sso-config-valid?
                                (fn [_cfg _sso] (reset! called? true) true)]
                    (th/management-command!
                     {::th/type :check-organization-sso
                      :organization-id (uuid/random)
                      :client-id "test-client"
                      :client-secret "test-secret"
                      :issuer "http://127.0.0.1/idp"}))]
      (t/is (th/success? out))
      (t/is (false? (-> out :result :valid)))
      (t/is (false? @called?)
            "OIDC validation should not run when the issuer is SSRF-blocked"))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; PUSH AUDIT EVENTS
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private http-request
  {:headers {"x-forwarded-for" "192.168.1.10"
             "x-real-ip" "192.168.1.10"}})

(t/deftest push-audit-events-stores-backend-source
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config #{:nexus}
      (let [prof (th/create-profile* 1 {:is-active true})
            params {::th/type :push-audit-events
                    :events [{:name "test-action"
                              :profile-id (:id prof)
                              :props {:key "val"}
                              :type "action"}]}
            params (with-meta params
                     {::http/request http-request})
            ;; The profile setup above emits membership events; drop them so
            ;; only the pushed events are counted below.
            _      (th/reset-mock! audit-mock)
            out    (th/management-command! params)]
        (t/is (nil? (:error out)))
        (t/is (:called? @audit-mock))
        (t/is (= 1 (:call-count @audit-mock)))
        (let [[_ event] (:call-args @audit-mock)]
          (t/is (= "test-action" (:name event)))
          (t/is (= "action" (:type event)))
          (t/is (= (:id prof) (:profile-id event)))
          (t/is (= "val" (get-in event [:props :key])))
          (t/is (some? (:tracked-at event))))))))

(t/deftest push-audit-events-type-defaults-to-action
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config #{:nexus}
      (let [prof   (th/create-profile* 1 {:is-active true})
            params {::th/type :push-audit-events
                    :events [{:name "no-type-event"
                              :profile-id (:id prof)}]}
            params (with-meta params
                     {::http/request http-request})
            ;; The profile setup above emits membership events; drop them so
            ;; only the pushed events are asserted below.
            _      (th/reset-mock! audit-mock)
            out    (th/management-command! params)]
        (t/is (nil? (:error out)))
        (let [[_ event] (:call-args @audit-mock)]
          (t/is (= "action" (:type event)))
          (t/is (= "no-type-event" (:name event))))))))

(t/deftest push-audit-events-multiple-events
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config #{:nexus}
      (let [prof   (th/create-profile* 1 {:is-active true})
            params {::th/type :push-audit-events
                    :events [{:name "event-a"
                              :profile-id (:id prof)
                              :type "action"}
                             {:name "event-b"
                              :profile-id (:id prof)
                              :type "action"}]}
            params (with-meta params
                     {::http/request http-request})
            ;; The profile setup above emits membership events; drop them so
            ;; only the pushed events are counted below.
            _      (th/reset-mock! audit-mock)
            out    (th/management-command! params)]
        (t/is (nil? (:error out)))
        (t/is (= 2 (:call-count @audit-mock)))
        (let [events (mapv second (:call-args-list @audit-mock))]
          (t/is (= "event-a" (:name (first events))))
          (t/is (= "event-b" (:name (second events)))))))))

(t/deftest push-audit-events-merges-context
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config #{:nexus}
      (let [prof   (th/create-profile* 1 {:is-active true})
            params {::th/type :push-audit-events
                    :events [{:name "context-test"
                              :profile-id (:id prof)
                              :type "action"
                              :context {:custom-key "custom-val"
                                        :foo "bar"}}]}
            params (with-meta params
                     {::http/request http-request})
            ;; The profile setup above emits membership events; drop them so
            ;; only the pushed events are asserted below.
            _      (th/reset-mock! audit-mock)
            out    (th/management-command! params)]
        (t/is (nil? (:error out)))
        (let [[_ event] (:call-args @audit-mock)]
          (t/is (= "custom-val" (get-in event [:context :custom-key])))
          (t/is (= "bar" (get-in event [:context :foo])))
          (t/is (= (:full cf/version) (get-in event [:context :version])))
          (t/is (= "app" (get-in event [:context :initiator]))))))))

(t/deftest push-audit-events-initiator-is-plain-string
  ;; Shared-key callers (e.g. admin-console) carry :app.http/auth-key-id as a
  ;; keyword; the stored initiator must be a plain string, and a
  ;; caller-supplied initiator must never survive (server context wins).
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config #{:nexus}
      (let [prof   (th/create-profile* 1 {:is-active true})
            params {::th/type :push-audit-events
                    :events [{:name "context-test"
                              :profile-id (:id prof)
                              :type "action"
                              :context {:custom-key "custom-val"
                                        :initiator "spoofed"}}]}
            params (with-meta params
                     {::http/request (assoc http-request
                                            ::http/auth-key-id :admin-console)})
            ;; The profile setup above emits membership events; drop them so
            ;; only the pushed events are asserted below.
            _      (th/reset-mock! audit-mock)
            out    (th/management-command! params)]
        (t/is (nil? (:error out)))
        (let [[_ event] (:call-args @audit-mock)]
          (t/is (= "custom-val" (get-in event [:context :custom-key])))
          (t/is (= "admin-console" (get-in event [:context :initiator])))
          (t/is (string? (get-in event [:context :initiator]))))))))

(t/deftest push-audit-events-keeps-file-event-without-team
  (with-mocks [audit-mock {:target 'app.loggers.audit/submit :return nil}]
    (th/with-audit-config #{:nexus}
      (let [prof   (th/create-profile* 1 {:is-active true})
            file   (th/create-file* 1 {:profile-id (:id prof)
                                       :project-id (:default-project-id prof)})
            params {::th/type :push-audit-events
                    :events [{:name "nitrate-action"
                              :profile-id (:id prof)
                              :props {:file-id (:id file)}
                              :type "action"}]}
            _      (th/reset-mock! audit-mock)
            out    (th/management-command!
                    (with-meta params {::http/request http-request}))
            [_ event] (:call-args @audit-mock)]
        (t/is (nil? (:error out)))
        (t/is (= 1 (:call-count @audit-mock)))
        (t/is (= (:id file) (get-in event [:props :file-id])))
        (t/is (not (contains? (:props event) :team-id)))))))

(t/deftest push-audit-events-preserves-team-types-in-full-and-shadow-rows
  (th/with-audit-config #{:nexus :telemetry} [audit/submit real-audit-submit]
    (let [prof    (th/create-profile* 1 {:is-active true})
          team-id (:default-team-id prof)
          params  {::th/type :push-audit-events
                   :events [{:name "nitrate-uuid-team"
                             :profile-id (:id prof)
                             :props {:team-id team-id}}
                            {:name "nitrate-string-team"
                             :profile-id (:id prof)
                             :props {:team-id (str team-id)
                                     :label "text"}}]}
          out     (th/management-command! (with-meta params {::http/request http-request}))
          rows    (->> (th/db-exec! ["select * from audit_log where name in ('nitrate-uuid-team', 'nitrate-string-team')"])
                       (mapv #(update % :props db/decode-transit-pgobject)))
          by-key  (into {} (map (juxt (juxt :name :source) identity)) rows)]
      (t/is (nil? (:error out)))
      (t/is (= 4 (count rows)))
      (t/is (every? #(= (:id prof) (:profile-id %)) rows))
      (t/is (= team-id (get-in by-key [["nitrate-uuid-team" "backend"] :props :team-id])))
      (t/is (= team-id (get-in by-key [["nitrate-uuid-team" "telemetry:backend"] :props :team-id])))
      (t/is (= (str team-id) (get-in by-key [["nitrate-string-team" "backend"] :props :team-id])))
      (t/is (= "text" (get-in by-key [["nitrate-string-team" "backend"] :props :label])))
      (t/is (not (contains? (:props (get by-key ["nitrate-string-team" "telemetry:backend"])) :team-id)))
      (t/is (not (contains? (:props (get by-key ["nitrate-string-team" "telemetry:backend"])) :label))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Tests: send-renewal-email
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- send-renewal-email-params
  [profile user-name]
  {::th/type :send-renewal-email
   :profile-id (:id profile)
   :user-email (:email profile)
   :user-name user-name
   :renewal-date "2026-01-01"
   :estimated-amount 42.0
   :organizations [{:id (uuid/random)
                    :name "Acme"
                    :initials "AC"
                    :logo nil
                    :avatar-bg-url nil}]})

(t/deftest send-renewal-email-falls-back-to-profile-fullname-when-name-is-nil
  ;; `nil` user-name means "no override": the RPC must look up the
  ;; account owner's real name instead of sending a blank greeting.
  (with-mocks [email-mock {:target 'app.email/send-template :return nil}
               nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true :fullname "Nitrate User"})
          out     (th/management-command! (send-renewal-email-params profile nil))]
      (t/is (th/success? out))
      (let [[_cfg params] (:call-args @email-mock)]
        (t/is (= "Nitrate User" (:user-name params)))))))

(t/deftest send-renewal-email-keeps-explicit-empty-name
  ;; An explicit "" means the caller deliberately wants no name shown
  ;; and must not be replaced by the profile's fullname.
  (with-mocks [email-mock {:target 'app.email/send-template :return nil}
               nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true :fullname "Nitrate User"})
          out     (th/management-command! (send-renewal-email-params profile ""))]
      (t/is (th/success? out))
      (let [[_cfg params] (:call-args @email-mock)]
        (t/is (= "" (:user-name params)))))))

(t/deftest send-renewal-email-treats-blank-name-as-empty
  ;; A blank name is trimmed and follows the same path as "": no name
  ;; is shown and the profile's fullname is not used.
  (with-mocks [email-mock {:target 'app.email/send-template :return nil}
               nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true :fullname "Nitrate User"})
          out     (th/management-command! (send-renewal-email-params profile "   "))]
      (t/is (th/success? out))
      (let [[_cfg params] (:call-args @email-mock)]
        (t/is (= "" (:user-name params)))))))

(t/deftest upload-organization-logo-rejects-forged-content
  ;; Same transit-forgery vector through the management API: without a
  ;; multipart request the wrapper must reject it at params validation.
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          params  {::th/type :upload-organization-logo
                   ::rpc/profile-id (:id profile)
                   :organization-id (uuid/random)
                   :content {:filename "evil.png"
                             :path (fs/path "/etc/passwd")
                             :mtype "image/png"
                             :size 123}}
          out     (th/management-command! params)]
      (t/is (th/ex-of-code? (:error out) :params-validation)))))

(t/deftest upload-organization-logo-sanitizes-svg
  ;; The logo lands in a public bucket, so an SVG with live markup must
  ;; be sanitized before it is stored.
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})
          content "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"64\" height=\"64\" id=\"x' onload='alert(1)\"><rect width=\"10\" height=\"10\"/></svg>"]
      (th/with-temp-file [path content]
        (let [params {::th/type :upload-organization-logo
                      ::rpc/profile-id (:id profile)
                      :organization-id (uuid/random)
                      :content {:filename "evil.svg"
                                :path path
                                :mtype "image/svg+xml"
                                :size (fs/size path)}}
              out    (th/multipart-management-command! params)]
          (t/is (th/success? out))
          (let [storage (:app.storage/storage th/*system*)
                sobject (sto/get-object storage (get-in out [:result :id]))
                stored  (slurp (sto/get-object-data storage sobject))
                parsed  (svg/parse-svg stored)]
            (t/is (not (contains? (:attrs parsed) :onload)))
            (t/is (= "x' onload='alert(1)" (get (:attrs parsed) :id)))))))))

(t/deftest upload-organization-logo-rejects-oversized-file
  ;; The sanitizer reads the whole logo, so the logo must honor the media
  ;; size limit before it is read.
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [profile (th/create-profile* 1 {:is-active true})]
      (th/with-temp-file [path "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect/></svg>"]
        (with-redefs [app.config/config (assoc app.config/config :media-max-file-size 1)]
          (let [params {::th/type :upload-organization-logo
                        ::rpc/profile-id (:id profile)
                        :organization-id (uuid/random)
                        :content {:filename "big.svg"
                                  :path path
                                  :mtype "image/svg+xml"
                                  :size (fs/size path)}}
                out    (th/multipart-management-command! params)]
            (t/is (th/ex-of-type? (:error out) :restriction))
            (t/is (th/ex-of-code? (:error out) :media-max-file-size-reached))))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Tests: set-organization-member-viewer
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- get-team-role
  [team-id profile-id]
  (when-let [rel (th/db-get :team-profile-rel {:team-id team-id :profile-id profile-id})]
    (cond
      (:is-owner rel) :owner
      (:is-admin rel) :admin
      (:can-edit rel) :editor
      :else           :viewer)))

(defn- insert-team-invitation
  [team-id email role created-by]
  (th/db-insert! :team-invitation
                 {:id (uuid/random)
                  :team-id team-id
                  :email-to email
                  :created-by created-by
                  :role role
                  :valid-until (ct/in-future "24h")}))

(t/deftest set-organization-member-viewer-limits-the-member-in-every-organization-team
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [calls         (atom [])
          owner         (th/create-profile* 1 {:is-active true :fullname "Org Owner"})
          member        (th/create-profile* 2 {:is-active true :email "member@example.com"})
          other         (th/create-profile* 3 {:is-active true})
          owned-team    (th/create-team* 1 {:profile-id (:id member)})
          admin-team    (th/create-team* 2 {:profile-id (:id other)})
          editor-team   (th/create-team* 3 {:profile-id (:id other)})
          viewer-team   (th/create-team* 4 {:profile-id (:id other)})
          outside-team  (th/create-team* 5 {:profile-id (:id other)})
          invited-team  (th/create-team* 6 {:profile-id (:id other)})
          _             (doseq [[team role] [[admin-team :admin]
                                             [editor-team :editor]
                                             [viewer-team :viewer]
                                             [outside-team :editor]]]
                          (th/create-team-role* {:team-id (:id team)
                                                 :profile-id (:id member)
                                                 :role role}))
          _             (insert-team-invitation (:id invited-team) "member@example.com" "admin" (:id other))
          _             (insert-team-invitation (:id outside-team) "member@example.com" "editor" (:id other))
          team-ids      (mapv :id [owned-team admin-team editor-team viewer-team invited-team
                                   {:id (:default-team-id member)}])
          out           (with-redefs [mbus/pub! (fn [_msgbus & {:keys [topic message]}]
                                                  (swap! calls conj {:topic topic :message message}))]
                          (th/management-command! {::th/type :set-organization-member-viewer
                                                   ::rpc/profile-id (:id owner)
                                                   :profile-id (:id member)
                                                   :organization-owner-id (:id owner)
                                                   :team-ids team-ids}))]

      (t/is (th/success? out))
      (t/is (= [{:id (:id owned-team) :name (:name owned-team)}]
               (-> out :result :transferred-teams)))

      ;; Every organization team the member could edit in now has them as viewer.
      (t/is (= :viewer (get-team-role (:id owned-team) (:id member))))
      (t/is (= :viewer (get-team-role (:id admin-team) (:id member))))
      (t/is (= :viewer (get-team-role (:id editor-team) (:id member))))
      (t/is (= :viewer (get-team-role (:id viewer-team) (:id member))))

      ;; The team they owned passes to the organization owner, who joins it.
      (t/is (= :owner (get-team-role (:id owned-team) (:id owner))))

      ;; Teams outside the organization and the personal team stay as they were.
      (t/is (= :editor (get-team-role (:id outside-team) (:id member))))
      (t/is (= :owner (get-team-role (:default-team-id member) (:id member))))

      ;; Pending invitations to organization teams become viewer invitations.
      (t/is (= "viewer" (:role (th/db-get :team-invitation {:team-id (:id invited-team)
                                                            :email-to "member@example.com"}))))
      (t/is (= "editor" (:role (th/db-get :team-invitation {:team-id (:id outside-team)
                                                            :email-to "member@example.com"}))))

      ;; The member's sessions learn about each change; only the former
      ;; owner message names the team and its new owner.
      (let [role-changes (->> @calls
                              (filter #(= :team-role-change (-> % :message :type)))
                              (map :message))]
        (t/is (= #{(:id owned-team) (:id admin-team) (:id editor-team)}
                 (into #{} (map :team-id) role-changes)))
        (t/is (every? #(= (:id member) (:topic %)) role-changes))
        (t/is (every? #(= :viewer (:role %)) role-changes))
        (t/is (= [{:team-name (:name owned-team) :new-owner-name "Org Owner"}]
                 (->> role-changes
                      (filter :new-owner-name)
                      (map #(select-keys % [:team-name :new-owner-name])))))))))

(def ^:private real-audit-submit audit/submit)

(t/deftest set-organization-member-viewer-records-the-invitations-it-downgrades
  ;; A pending invitation whose role the organization owner changes by hand
  ;; leaves an `update-team-invitation-role` event; the ones this command
  ;; turns into viewer invitations must leave the same event, tagged with
  ;; the organization so a team moved before archiving cannot misroute it.
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}
               mbus-mock    {:target 'app.msgbus/pub! :return nil}]
    (with-redefs [audit/submit      real-audit-submit
                  cf/audit-persist? true]
      (let [org-id       (uuid/random)
            owner        (th/create-profile* 1 {:is-active true})
            member       (th/create-profile* 2 {:is-active true :email "member@example.com"})
            other        (th/create-profile* 3 {:is-active true})
            editor-team  (th/create-team* 1 {:profile-id (:id other)})
            admin-team   (th/create-team* 2 {:profile-id (:id other)})
            viewer-team  (th/create-team* 3 {:profile-id (:id other)})
            outside-team (th/create-team* 4 {:profile-id (:id other)})
            _            (insert-team-invitation (:id editor-team) "member@example.com" "editor" (:id other))
            _            (insert-team-invitation (:id admin-team) "member@example.com" "admin" (:id other))
            _            (insert-team-invitation (:id viewer-team) "member@example.com" "viewer" (:id other))
            _            (insert-team-invitation (:id outside-team) "member@example.com" "editor" (:id other))
            out          (th/management-command! {::th/type :set-organization-member-viewer
                                                  ::rpc/profile-id (:id owner)
                                                  :profile-id (:id member)
                                                  :organization-owner-id (:id owner)
                                                  :organization-id org-id
                                                  :team-ids (mapv :id [editor-team admin-team viewer-team])})
            events       (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = 'update-team-invitation-role'"])
                              (mapv #(update % :props db/decode-transit-pgobject)))]

        (t/is (th/success? out))
        (t/is (= 2 (count events)))
        (t/is (every? #(= (:id owner) (:profile-id %)) events))
        (t/is (= #{{:organization-id org-id :team-id (:id editor-team)
                    :email "member@example.com" :role :viewer}
                   {:organization-id org-id :team-id (:id admin-team)
                    :email "member@example.com" :role :viewer}}
                 (into #{} (map :props) events)))))))

(t/deftest set-organization-member-viewer-emits-membership-change-events
  ;; The downgrades themselves (not only the invitation downgrades)
  ;; record update-team-member-role events with explicit flags, so a
  ;; projection can follow ownership transfers and viewer limits.
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}
               mbus-mock    {:target 'app.msgbus/pub! :return nil}]
    (with-redefs [audit/submit      real-audit-submit
                  cf/audit-persist? true]
      (let [owner         (th/create-profile* 1 {:is-active true})
            member        (th/create-profile* 2 {:is-active true})
            other         (th/create-profile* 3 {:is-active true})
            owned-team    (th/create-team* 1 {:profile-id (:id member)})
            editor-team   (th/create-team* 2 {:profile-id (:id other)})
            personal-team (th/create-team* 3 {:profile-id (:id member)})
            viewer-team   (th/create-team* 4 {:profile-id (:id other)})
            _             (th/create-team-role* {:team-id (:id editor-team)
                                                 :profile-id (:id member)
                                                 :role :editor})
            _             (th/create-team-role* {:team-id (:id viewer-team)
                                                 :profile-id (:id member)
                                                 :role :viewer})
            _             (th/db-exec! ["DELETE FROM audit_log"])
            params        {::th/type :set-organization-member-viewer
                           ::rpc/profile-id (:id owner)
                           :profile-id (:id member)
                           :organization-owner-id (:id owner)
                           :team-ids [(:id owned-team) (:id editor-team) (:id viewer-team)]
                           :default-team-id (:id personal-team)}
            out           (th/management-command! params)
            events        (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name IN ('update-team-member-role', 'add-team-member') ORDER BY seq"])
                               (mapv #(update % :props db/decode-transit-pgobject)))
            updates       (filterv #(= "update-team-member-role" (:name %)) events)
            find-event    (fn [team-id member-id]
                            (first (filter #(and (= team-id (get-in % [:props :team-id]))
                                                 (= member-id (get-in % [:props :member-id])))
                                           updates)))]
        (t/is (th/success? out))
        ;; The organization owner joins the owned team first (an insert).
        (let [adds (filterv #(= "add-team-member" (:name %)) events)]
          (t/is (= 1 (count adds)))
          (t/is (= (:id owner) (get-in (first adds) [:profile-id])))
          (t/is (= (:id owner) (get-in (first adds) [:props :member-id])))
          (t/is (= (:id owned-team) (get-in (first adds) [:props :team-id]))))
        (t/is (= 3 (count updates)))
        ;; The former owner is downgraded after the takeover, in seq order.
        (let [owned-updates (filterv #(= (:id owned-team) (get-in % [:props :team-id])) updates)]
          (t/is (= [(:id member)] (mapv #(get-in % [:props :member-id]) owned-updates)))
          (t/is (= {:is-owner false :is-admin false :can-edit false}
                   (select-keys (get-in (first owned-updates) [:props]) [:is-owner :is-admin :can-edit]))))
        (let [props (:props (find-event (:id editor-team) (:id member)))]
          (t/is (= :viewer (:role props)))
          (t/is (= {:is-owner false :is-admin false :can-edit false}
                   (select-keys props [:is-owner :is-admin :can-edit]))))
        (let [props (:props (find-event (:id personal-team) (:id member)))]
          (t/is (= :owner (:role props)))
          (t/is (= {:is-owner true :is-admin false :can-edit false}
                   (select-keys props [:is-owner :is-admin :can-edit]))))
        (t/is (nil? (find-event (:id viewer-team) (:id member))))
        (t/is (every? #(not (contains? (:props %) :team-is-default)) events))
        (t/is (= (:id owner) (:profile-id (find-event (:id editor-team) (:id member)))))
        (t/is (th/success? (th/management-command! params)))
        (t/is (= 3 (count (th/db-exec! ["SELECT id FROM audit_log WHERE name = 'update-team-member-role'"]))))))))

(t/deftest set-organization-member-viewer-records-invitations-without-an-organization
  ;; An older Nitrate does not send the organization: the event keeps the
  ;; props of the change made by hand.
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}
               mbus-mock    {:target 'app.msgbus/pub! :return nil}]
    (with-redefs [audit/submit      real-audit-submit
                  cf/audit-persist? true]
      (let [owner  (th/create-profile* 1 {:is-active true})
            member (th/create-profile* 2 {:is-active true :email "member@example.com"})
            other  (th/create-profile* 3 {:is-active true})
            team   (th/create-team* 1 {:profile-id (:id other)})
            _      (insert-team-invitation (:id team) "member@example.com" "editor" (:id other))
            out    (th/management-command! {::th/type :set-organization-member-viewer
                                            ::rpc/profile-id (:id owner)
                                            :profile-id (:id member)
                                            :organization-owner-id (:id owner)
                                            :team-ids [(:id team)]})
            events (->> (th/db-exec! ["SELECT * FROM audit_log WHERE name = 'update-team-invitation-role'"])
                        (mapv #(update % :props db/decode-transit-pgobject)))]

        (t/is (th/success? out))
        (t/is (= [{:team-id (:id team) :email "member@example.com" :role :viewer}]
                 (mapv :props events)))))))

(t/deftest set-organization-member-viewer-promotes-an-organization-owner-already-in-the-team
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}
               mbus-mock    {:target 'app.msgbus/pub! :return nil}]
    (let [owner      (th/create-profile* 1 {:is-active true})
          member     (th/create-profile* 2 {:is-active true})
          owned-team (th/create-team* 1 {:profile-id (:id member)})
          _          (th/create-team-role* {:team-id (:id owned-team)
                                            :profile-id (:id owner)
                                            :role :viewer})
          out        (th/management-command! {::th/type :set-organization-member-viewer
                                              ::rpc/profile-id (:id owner)
                                              :profile-id (:id member)
                                              :organization-owner-id (:id owner)
                                              :team-ids [(:id owned-team)]})]
      (t/is (th/success? out))
      (t/is (= :owner (get-team-role (:id owned-team) (:id owner))))
      (t/is (= :viewer (get-team-role (:id owned-team) (:id member))))
      (t/is (= 2 (count (th/db-query :team-profile-rel {:team-id (:id owned-team)})))))))

(t/deftest set-organization-member-viewer-rejects-the-organization-owner
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [owner      (th/create-profile* 1 {:is-active true})
          owned-team (th/create-team* 1 {:profile-id (:id owner)})
          out        (th/management-command! {::th/type :set-organization-member-viewer
                                              ::rpc/profile-id (:id owner)
                                              :profile-id (:id owner)
                                              :organization-owner-id (:id owner)
                                              :team-ids [(:id owned-team)]})]
      (t/is (not (th/success? out)))
      (t/is (th/ex-of-code? (:error out) :cant-change-organization-owner-role))
      (t/is (= :owner (get-team-role (:id owned-team) (:id owner)))))))

;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;
;; Tests: Personal Projects of a Viewer (read-only owner)
;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- get-membership-flags
  [team-id profile-id]
  (-> (th/db-get :team-profile-rel {:team-id team-id :profile-id profile-id})
      (select-keys [:is-owner :is-admin :can-edit])))

(defn- run-capturing-messages
  "Runs `f` and answers its result with the messages it publishes."
  [f]
  (let [calls (atom [])
        out   (with-redefs [mbus/pub! (fn [_msgbus & {:keys [topic message]}]
                                        (swap! calls conj {:topic topic :message message}))]
                (f))]
    [out @calls]))

(defn- permission-changes
  [calls]
  (->> calls
       (map :message)
       (filter #(= :team-permissions-change (:type %)))))

(t/deftest set-organization-member-viewer-makes-the-personal-projects-read-only
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [owner         (th/create-profile* 1 {:is-active true})
          member        (th/create-profile* 2 {:is-active true})
          personal-team (th/create-team* 1 {:profile-id (:id member)})
          params        {::th/type :set-organization-member-viewer
                         ::rpc/profile-id (:id owner)
                         :profile-id (:id member)
                         :organization-owner-id (:id owner)
                         :organization-id (uuid/random)
                         ;; The backfill sends no other team.
                         :team-ids []
                         :default-team-id (:id personal-team)}
          [out calls]   (run-capturing-messages #(th/management-command! params))]

      (t/is (th/success? out))
      (t/is (= [] (-> out :result :transferred-teams)))

      ;; The member keeps the team, as a read-only owner.
      (t/is (= {:is-owner true :is-admin false :can-edit false}
               (get-membership-flags (:id personal-team) (:id member))))
      (t/is (= 1 (count (th/db-query :team-profile-rel {:team-id (:id personal-team)}))))

      (t/is (= [{:type :team-permissions-change
                 :topic (:id member)
                 :team-id (:id personal-team)
                 :permissions {:is-owner true :is-admin false :can-edit false}}]
               (permission-changes calls)))

      (t/testing "a second call changes and announces nothing"
        (let [[out calls] (run-capturing-messages #(th/management-command! params))]
          (t/is (th/success? out))
          (t/is (= {:is-owner true :is-admin false :can-edit false}
                   (get-membership-flags (:id personal-team) (:id member))))
          (t/is (empty? (permission-changes calls))))))))

(t/deftest set-organization-member-viewer-never-hands-over-the-personal-projects
  ;; Even when Nitrate lists the Personal Projects team with the other
  ;; teams, the member keeps it.
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}
               mbus-mock    {:target 'app.msgbus/pub! :return nil}]
    (let [owner         (th/create-profile* 1 {:is-active true})
          member        (th/create-profile* 2 {:is-active true})
          personal-team (th/create-team* 1 {:profile-id (:id member)})
          owned-team    (th/create-team* 2 {:profile-id (:id member)})
          out           (th/management-command! {::th/type :set-organization-member-viewer
                                                 ::rpc/profile-id (:id owner)
                                                 :profile-id (:id member)
                                                 :organization-owner-id (:id owner)
                                                 :team-ids [(:id personal-team) (:id owned-team)]
                                                 :default-team-id (:id personal-team)})]
      (t/is (th/success? out))
      (t/is (= [(:id owned-team)] (mapv :id (-> out :result :transferred-teams))))
      (t/is (= {:is-owner true :is-admin false :can-edit false}
               (get-membership-flags (:id personal-team) (:id member))))
      (t/is (nil? (th/db-get :team-profile-rel {:team-id (:id personal-team) :profile-id (:id owner)})))
      (t/is (= :viewer (get-team-role (:id owned-team) (:id member)))))))

(t/deftest set-organization-member-viewer-leaves-a-personal-projects-it-does-not-own
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [owner       (th/create-profile* 1 {:is-active true})
          member      (th/create-profile* 2 {:is-active true})
          other       (th/create-profile* 3 {:is-active true})
          team        (th/create-team* 1 {:profile-id (:id other)})
          _           (th/create-team-role* {:team-id (:id team)
                                             :profile-id (:id member)
                                             :role :editor})
          [out calls] (run-capturing-messages
                       #(th/management-command! {::th/type :set-organization-member-viewer
                                                 ::rpc/profile-id (:id owner)
                                                 :profile-id (:id member)
                                                 :organization-owner-id (:id owner)
                                                 :team-ids []
                                                 :default-team-id (:id team)}))]
      (t/is (th/success? out))
      (t/is (= :editor (get-team-role (:id team) (:id member))))
      (t/is (empty? (permission-changes calls))))))

(t/deftest set-organization-member-editor-gives-the-personal-projects-back
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [owner         (th/create-profile* 1 {:is-active true})
          member        (th/create-profile* 2 {:is-active true})
          other         (th/create-profile* 3 {:is-active true})
          personal-team (th/create-team* 1 {:profile-id (:id member)})
          other-team    (th/create-team* 2 {:profile-id (:id other)})
          _             (th/create-team-role* {:team-id (:id other-team)
                                               :profile-id (:id member)
                                               :role :editor})
          _             (with-redefs [mbus/pub! (constantly nil)]
                          (th/management-command! {::th/type :set-organization-member-viewer
                                                   ::rpc/profile-id (:id owner)
                                                   :profile-id (:id member)
                                                   :organization-owner-id (:id owner)
                                                   :team-ids [(:id other-team)]
                                                   :default-team-id (:id personal-team)}))
          params        {::th/type :set-organization-member-editor
                         ::rpc/profile-id (:id owner)
                         :profile-id (:id member)
                         :organization-id (uuid/random)
                         :default-team-id (:id personal-team)}
          [out calls]   (run-capturing-messages #(th/management-command! params))]

      (t/is (th/success? out))
      (t/is (nil? (:result out)))
      (t/is (= {:is-owner true :is-admin true :can-edit true}
               (get-membership-flags (:id personal-team) (:id member))))
      (t/is (= [{:type :team-permissions-change
                 :topic (:id member)
                 :team-id (:id personal-team)
                 :permissions {:is-owner true :is-admin true :can-edit true}}]
               (permission-changes calls)))

      ;; The roles in the other teams of the organization stay lowered.
      (t/is (= :viewer (get-team-role (:id other-team) (:id member))))

      (t/testing "a second call changes and announces nothing"
        (let [[out calls] (run-capturing-messages #(th/management-command! params))]
          (t/is (th/success? out))
          (t/is (= {:is-owner true :is-admin true :can-edit true}
                   (get-membership-flags (:id personal-team) (:id member))))
          (t/is (empty? (permission-changes calls))))))))

(t/deftest set-organization-member-editor-leaves-other-memberships-alone
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [owner       (th/create-profile* 1 {:is-active true})
          member      (th/create-profile* 2 {:is-active true})
          other       (th/create-profile* 3 {:is-active true})
          team        (th/create-team* 1 {:profile-id (:id other)})
          _           (th/create-team-role* {:team-id (:id team)
                                             :profile-id (:id member)
                                             :role :viewer})
          [out calls] (run-capturing-messages
                       #(th/management-command! {::th/type :set-organization-member-editor
                                                 ::rpc/profile-id (:id owner)
                                                 :profile-id (:id member)
                                                 :organization-id (uuid/random)
                                                 :default-team-id (:id team)}))]
      (t/is (th/success? out))
      (t/is (= :viewer (get-team-role (:id team) (:id member))))
      (t/is (empty? (permission-changes calls))))))

(t/deftest set-organization-member-editor-rejects-other-shared-keys
  (with-mocks [nitrate-mock {:target 'app.nitrate/call :return nil}]
    (let [member (th/create-profile* 1 {:is-active true})
          team   (th/create-team* 1 {:profile-id (:id member)})
          _      (th/db-update! :team-profile-rel
                                {:is-owner true :is-admin false :can-edit false}
                                {:team-id (:id team) :profile-id (:id member)})
          out    (th/management-command! {::th/type :set-organization-member-editor
                                          ::rpc/auth-key-id :exporter
                                          :profile-id (:id member)
                                          :organization-id (uuid/random)
                                          :default-team-id (:id team)})]
      (t/is (not (th/success? out)))
      (t/is (= :shared-key-not-allowed (th/ex-code (:error out))))
      (t/is (= {:is-owner true :is-admin false :can-edit false}
               (get-membership-flags (:id team) (:id member)))))))

(t/deftest notify-organization-deletion-gives-kept-personal-projects-back
  (let [summary-ref (atom nil)]
    (with-mocks [nitrate-mock {:target 'app.nitrate/call
                               :return (fn [_cfg _method _params] @summary-ref)}
                 wrk-mock     {:target 'app.jobs/submit :return nil}
                 mbus-mock    {:target 'app.msgbus/pub! :return nil}]
      (let [member        (th/create-profile* 1 {:is-active true})
            personal-team (th/create-team* 1 {:profile-id (:id member)})
            project       (th/create-project* 1 {:profile-id (:id member)
                                                 :team-id (:id personal-team)})
            _             (th/create-file* 1 {:profile-id (:id member)
                                              :project-id (:id project)})
            _             (th/db-update! :team-profile-rel
                                         {:is-owner true :is-admin false :can-edit false}
                                         {:team-id (:id personal-team) :profile-id (:id member)})
            organization-id (uuid/random)
            _             (reset! summary-ref {:id organization-id
                                               :name "Acme"
                                               :teams [{:id (:id personal-team)
                                                        :is-your-penpot true}]})
            out           (th/management-command! {::th/type :notify-organization-deletion
                                                   ::rpc/profile-id (:id member)
                                                   :organization-id organization-id})]
        (t/is (th/success? out))
        (t/is (= {:is-owner true :is-admin true :can-edit true}
                 (get-membership-flags (:id personal-team) (:id member))))))))

(t/deftest reassignment-skips-marked-admin-before-live-editor
  (with-redefs [nitrate/call (constantly {:is-member false})]
    (let [owner  (:id (th/create-profile* 1))
          admin  (:id (th/create-profile* 2))
          editor (:id (th/create-profile* 3))
          team   (th/create-team* 1 {:profile-id owner})]
      (th/create-team-role* {:team-id (:id team) :profile-id admin :role :admin})
      (th/create-team-role* {:team-id (:id team) :profile-id editor :role :editor})
      (with-redefs [nitrate/get-team-organization-viewer-ids-strict (constantly #{})]
        (let [pick #(:reassign-to (nmgt/add-reassign-to th/*system* owner nil team))]
          (t/is (= admin (pick)))
          (th/db-update! :profile {:deleted-at (ct/in-future "1h")} {:id admin})
          (t/is (= editor (pick))))))))
