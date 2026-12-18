;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.rpc-organization-batch-sso-test
  (:require
   [app.common.exceptions :as ex]
   [app.common.time :as ct]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.http.session :as session]
   [app.loggers.audit :as audit]
   [app.nitrate :as nitrate]
   [app.rpc :as rpc]
   [backend-tests.helpers :as th]
   [clojure.test :as t]))

(t/use-fixtures :once th/state-init)
(t/use-fixtures :each th/database-reset)

(defn- gated-command
  [params]
  (binding [cf/flags (conj cf/flags :admin-console)]
    (let [methods (#'rpc/resolve-methods th/*system*)]
      (binding [th/*system* (assoc th/*system* :app.rpc/methods methods)]
        (th/command! params)))))

(defn- fixture
  []
  (let [profile (th/create-profile* 1 {:is-active true})
        team    (th/create-team* 1 {:profile-id (:id profile)})]
    {:profile profile :team team :org-a (uuid/random) :org-b (uuid/random)}))

(defn- request
  [{:keys [profile team]} organizations]
  {::th/type :all-team-members-in-organizations
   ::rpc/profile-id (:id profile)
   :team-id (:id team)
   :organization-ids organizations})

(defn- nitrate-mock
  [events member-fn]
  (fn [_cfg method params]
    (swap! events conj [method (:organization-id params)])
    (case method
      :get-organization-membership (member-fn (:organization-id params))
      :get-organization-members []
      nil)))

(defn- member
  [id]
  {:organization-id id :is-member true})

(defn- policy-mock
  [events policies]
  (fn [_cfg organization-id team-id _profile-id]
    (swap! events conj [:policy (or organization-id team-id)])
    (merge {:organization-id organization-id :active false :has-issuer false :exempt false}
           (get policies organization-id))))

(t/deftest validates-all-memberships-before-checking-distinct-policies
  (let [{:keys [org-a org-b] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (policy-mock events {})
                  audit/submit (constantly nil)]
      (let [out (gated-command (request f [org-a org-b org-a]))
            events @events]
        (t/is (th/success? out))
        (t/is (= {org-a false org-b false} (:result out)))
        (t/is (= [[:get-organization-membership org-a]
                  [:get-organization-membership org-b]]
                 (take 2 events)))
        (t/is (= 1 (count (filter #{[:policy org-a]} events))))
        (t/is (= 1 (count (filter #{[:policy org-b]} events))))
        (t/is (= 1 (count (filter #{[:get-organization-members org-a]} events))))))))

(t/deftest rejects-inaccessible-organization-before-any-policy-or-member-read
  (let [{:keys [org-a org-b] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events #(assoc (member %) :is-member (not= % org-b)))
                  nitrate/get-sso-policy (policy-mock events {})]
      (let [out (gated-command (request f [org-a org-b]))]
        (t/is (= :user-doesnt-belong-organization (th/ex-code (:error out))))
        (t/is (= [[:get-organization-membership org-a]
                  [:get-organization-membership org-b]] @events))))))

(t/deftest rejects-an-inconclusive-membership-before-any-policy-or-member-read
  (let [{:keys [org-a org-b] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events #(when (= % org-a) (member %)))
                  nitrate/get-sso-policy (policy-mock events {})]
      (let [out (gated-command (request f [org-a org-b]))]
        (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
        (t/is (= [[:get-organization-membership org-a]
                  [:get-organization-membership org-b]] @events))))))

(t/deftest rejects-confirmed-absent-organization-before-policy-lookup
  (let [{:keys [org-a] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events (constantly ::nitrate/absent))
                  nitrate/get-sso-policy (policy-mock events {})]
      (let [out (gated-command (request f [org-a]))]
        (t/is (= :organization-does-not-exist (th/ex-code (:error out))))
        (t/is (= [[:get-organization-membership org-a]] @events))))))

(t/deftest rejects-membership-for-a-different-organization
  (let [{:keys [org-a org-b] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events (constantly (member org-b)))
                  nitrate/get-sso-policy (policy-mock events {})]
      (let [out (gated-command (request f [org-a]))]
        (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
        (t/is (= [[:get-organization-membership org-a]] @events))))))

(t/deftest rejects-nonadmin-before-any-organization-lookup
  (let [{:keys [team org-a] :as f} (fixture)
        stranger (th/create-profile* 2 {:is-active true})
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (policy-mock events {})]
      (let [out (gated-command (request (assoc f :profile stranger :team team) [org-a]))]
        (t/is (= :insufficient-permissions (th/ex-code (:error out))))
        (t/is (empty? @events))))))

(t/deftest active-policy-challenges-only-after-every-membership-is-validated
  (let [{:keys [org-a org-b] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (policy-mock events {org-b {:active true :has-issuer true}})]
      (let [out (gated-command (request f [org-a org-b]))]
        (t/is (= :nitrate-sso-required (th/ex-code (:error out))))
        (t/is (= org-b (:organization-id (ex-data (:error out)))))
        (t/is (= [[:get-organization-membership org-a]
                  [:get-organization-membership org-b]] (take 2 @events)))
        (t/is (not-any? #(= :get-organization-members (first %)) @events))))))

(t/deftest unavailable-policy-prevents-any-member-read
  (let [{:keys [org-a] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (fn [& _] (ex/raise :type :nitrate-unavailable))]
      (let [out (gated-command (request f [org-a]))]
        (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
        (t/is (not-any? #(= :get-organization-members (first %)) @events))))))

(t/deftest mismatched-exempt-policy-is-not-used-or-cached
  (let [{:keys [org-a org-b] :as f} (fixture)
        events (atom [])
        policy (atom {:organization-id org-b :active true :has-issuer true :exempt true})]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (fn [_cfg organization-id team-id _profile-id]
                                           (swap! events conj [:policy (or organization-id team-id)])
                                           (when organization-id @policy))
                  audit/submit (constantly nil)]
      (let [out (gated-command (request f [org-a]))]
        (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
        (t/is (not-any? #(= :get-organization-members (first %)) @events)))
      (reset! policy {:organization-id org-a :active false})
      (t/is (th/success? (gated-command (request f [org-a]))))
      (t/is (= 2 (count (filter #{[:policy org-a]} @events)))))))

(t/deftest mismatched-inactive-policy-cannot-authorize-an-organization
  (let [{:keys [org-a org-b] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (policy-mock events {org-a {:organization-id org-b :active false}})]
      (let [out (gated-command (request f [org-a]))]
        (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
        (t/is (not-any? #(= :get-organization-members (first %)) @events))))))

(t/deftest mismatched-policy-cannot-use-another-organizations-session-grant
  (let [{:keys [profile org-a org-b] :as f} (fixture)
        events (atom [])
        params (with-meta (request f [org-a])
                 {:app.http/request
                  {::session/session {:profile-id (:id profile)
                                      :props {:sso {org-b (ct/in-future {:hours 1})}}}}})]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (policy-mock events {org-a {:organization-id org-b
                                                                     :active true :has-issuer true}})]
      (let [out (gated-command params)]
        (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
        (t/is (not-any? #(= :get-organization-members (first %)) @events))))))

(t/deftest exempt-policy-allows-the-member-read
  (let [{:keys [org-a] :as f} (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (policy-mock events {org-a {:active true :has-issuer true :exempt true}})
                  audit/submit (constantly nil)]
      (t/is (th/success? (gated-command (request f [org-a]))))
      (t/is (some #{[:get-organization-members org-a]} @events)))))

(t/deftest granted-policy-allows-the-member-read
  (let [{:keys [profile org-a] :as f} (fixture)
        events (atom [])
        params (with-meta (request f [org-a])
                 {:app.http/request
                  {::session/session {:profile-id (:id profile)
                                      :props {:sso {org-a (ct/in-future {:hours 1})}}}}})]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (policy-mock events {org-a {:active true :has-issuer true}})
                  audit/submit (constantly nil)]
      (t/is (th/success? (gated-command params)))
      (t/is (some #{[:get-organization-members org-a]} @events)))))

(t/deftest accepted-team-authorization-remains-a-request-snapshot
  (let [{:keys [profile team org-a] :as f} (fixture)
        events (atom [])
        revoked (atom false)]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy
                  (fn [_cfg organization-id _team-id _profile-id]
                    (when (compare-and-set! revoked false true)
                      (th/db-update! :team-profile-rel
                                     {:is-owner false :is-admin false :can-edit false}
                                     {:team-id (:id team) :profile-id (:id profile)}))
                    {:organization-id organization-id :active false :has-issuer false :exempt false})
                  audit/submit (constantly nil)]
      (t/is (th/success? (gated-command (request f [org-a]))))
      (t/is @revoked)
      (t/is (some #{[:get-organization-members org-a]} @events)))))

(t/deftest handler-receives-the-original-config-after-preparation
  (let [{:keys [org-a] :as f} (fixture)
        deadlines (atom {})]
    (with-redefs [nitrate/call (fn [cfg method params]
                                 (swap! deadlines assoc method (::nitrate/deadline cfg))
                                 (case method
                                   :get-organization-membership (member (:organization-id params))
                                   :get-organization-members []
                                   nil))
                  nitrate/get-sso-policy (fn [_cfg org-id _team-id _profile-id]
                                           {:organization-id org-id :active false})
                  audit/submit (constantly nil)]
      (t/is (th/success? (gated-command (request f [org-a]))))
      (t/is (integer? (:get-organization-membership @deadlines)))
      (t/is (contains? @deadlines :get-organization-members))
      (t/is (nil? (:get-organization-members @deadlines))))))

(t/deftest batch-memberships-and-policy-share-one-budget
  (let [{:keys [org-a org-b] :as f} (fixture)
        clock (atom 0)
        events (atom [])]
    (with-redefs [nitrate/now-nanos (fn [] @clock)
                  nitrate/call (fn [cfg method params]
                                 (swap! events conj [method (:organization-id params)])
                                 (#'nitrate/check-budget (::nitrate/deadline cfg) "membership")
                                 (swap! clock + (* 16 1000 1000000))
                                 (member (:organization-id params)))
                  nitrate/get-sso-policy (fn [cfg _organization-id _team-id _profile-id]
                                           (#'nitrate/check-budget (::nitrate/deadline cfg) "policy"))]
      (let [out (gated-command (request f [org-a org-b org-a]))]
        (t/is (= :nitrate-unavailable (th/ex-type (:error out))))
        (t/is (= [[:get-organization-membership org-a]
                  [:get-organization-membership org-b]] @events))))))

(t/deftest empty-organization-list-returns-an-empty-map
  (let [f (fixture)
        events (atom [])]
    (with-redefs [nitrate/call (nitrate-mock events member)
                  nitrate/get-sso-policy (policy-mock events {})
                  audit/submit (constantly nil)]
      (let [out (gated-command (request f []))]
        (t/is (th/success? out))
        (t/is (= {} (:result out)))
        (t/is (not-any? #(= :get-organization-membership (first %)) @events))))))

(t/deftest disabled-admin-console-preserves-the-empty-result
  (let [{:keys [org-a] :as f} (fixture)]
    (binding [cf/flags (disj cf/flags :admin-console)]
      (with-redefs [nitrate/call (fn [& _] (throw (Exception. "unexpected nitrate call")))]
        (let [out (th/command! (request f [org-a]))]
          (t/is (th/success? out))
          (t/is (= {} (:result out))))))))
