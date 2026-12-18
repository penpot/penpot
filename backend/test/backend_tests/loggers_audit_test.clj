;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns backend-tests.loggers-audit-test
  "Tests for the anonymisation filter applied to the telemetry shadow rows."
  (:require
   [app.common.json :as json]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.jobs :as jobs]
   [app.loggers.audit :as audit]
   [app.loggers.webhooks :as-alias webhooks]
   [app.rpc :as-alias rpc]
   [app.util.services :as-alias sv]
   [clojure.test :as t]
   [yetti.request]))

(def ^:private profile-id (uuid/next))

(defn- shadow-props
  [event]
  (:props (audit/filter-telemetry-props event)))

(t/deftest identify-keeps-the-session-origin-fields
  (let [props (shadow-props {:source "frontend"
                             :type "identify"
                             :name "signin"
                             :props {:id profile-id
                                     :auth-backend "penpot"
                                     :source "register"
                                     :activation "immediate"}})]
    (t/is (= "register" (:source props)))
    (t/is (= "immediate" (:activation props)))
    (t/is (= "penpot" (:auth-backend props)))
    (t/is (= profile-id (:id props)))))

(t/deftest identify-drops-personal-data-and-derives-the-domain
  (let [props (shadow-props {:source "frontend"
                             :type "identify"
                             :name "signin"
                             :props {:id profile-id
                                     :email "someone@example.com"
                                     :fullname "Some One"}})]
    (t/is (not (contains? props :email)))
    (t/is (not (contains? props :fullname)))
    (t/is (= "example.com" (:email-domain props)))))

(t/deftest backend-auth-event-keeps-activation-and-drops-action
  (let [props (shadow-props {:source "backend"
                             :type "action"
                             :name "register-profile"
                             :props {:id profile-id
                                     :activation "email-verification"
                                     :action "register"}})]
    (t/is (= "email-verification" (:activation props)))
    (t/is (not (contains? props :action)))))

(t/deftest absent-origin-fields-are-not-emitted-as-nil
  (let [props (shadow-props {:source "frontend"
                             :type "identify"
                             :name "signin"
                             :props {:id profile-id}})]
    (t/is (not (contains? props :source)))
    (t/is (not (contains? props :activation)))
    (t/is (not (contains? props :auth-backend)))
    (t/is (not (contains? props :email-domain)))))

(t/deftest strings-outside-the-allowlist-are-dropped
  (let [props (shadow-props {:source "frontend"
                             :type "identify"
                             :name "signin"
                             :props {:id profile-id
                                     :fullname "Some One"
                                     :anything "else"}})]
    (t/is (not (contains? props :fullname)))
    (t/is (not (contains? props :anything)))))

(t/deftest events-outside-the-auth-branch-keep-the-default-filter
  (let [props (shadow-props {:source "backend"
                             :type "action"
                             :name "create-file"
                             :props {:id profile-id
                                     :team-id profile-id
                                     :activation "immediate"}})]
    (t/is (= profile-id (:id props)))
    (t/is (= profile-id (:team-id props)))
    (t/is (not (contains? props :activation)))))

(t/deftest organization-sso-exception-access-keeps-only-ids-in-telemetry
  (let [organization-id (uuid/next)
        team-id         (uuid/next)
        props           (shadow-props {:source "backend"
                                       :type "action"
                                       :name "organization-sso-exception-access"
                                       :props {:organization-id organization-id
                                               :team-id team-id
                                               :method "get-file"
                                               :resources [{:type :file
                                                            :id (uuid/next)}]}})]
    (t/is (= organization-id (:organization-id props)))
    (t/is (= team-id (:team-id props)))
    (t/is (not (contains? props :method)))
    (t/is (not (contains? props :resources)))))

(t/deftest operation-exemptions-are-excluded-from-telemetry
  (let [props (shadow-props {:source "backend" :type "action" :name "create-file"
                             :props {:team-id (uuid/next)
                                     :sso-exemptions [{:organization-id (uuid/next)}]}})]
    (t/is (contains? props :team-id))
    (t/is (not (contains? props :sso-exemptions)))))

(t/deftest rpc-reserved-props-cannot-be-forged-across-json
  (let [source     (uuid/next)
        dest       (uuid/next)
        org        (uuid/next)
        exemptions [{:organization-id org}]
        request    (reify yetti.request/IRequest
                     (get-header [_ _] nil)
                     (remote-addr [_] "127.0.0.1"))
        params     (with-meta
                     {::rpc/profile-id profile-id
                      ::rpc/request-at (ct/now)
                      :source-team-id source
                      :dest-team-id dest
                      :sso-exemptions "forged-keyword"
                      :ssoExemptions "forged-camel-keyword"
                      'ssoExemptions "forged-camel-symbol"
                      'sso-exemptions "forged-kebab-symbol"
                      "sso-exemptions" "forged-kebab"
                      "ssoExemptions" "forged-camel"
                      :moveAuditScope "forged-camel-keyword"
                      'moveAuditScope "forged-camel-symbol"
                      'move-audit-scope "forged-kebab-symbol"
                      "move-audit-scope" "forged-kebab"
                      "moveAuditScope" "forged-camel"}
                     {:app.http/request request})
        event      (audit/prepare-rpc-event {::rpc/module "main"}
                                            {::sv/name "move-files"}
                                            params (with-meta {} {::audit/props {:source-team-id source
                                                                                 :dest-team-id dest}})
                                            exemptions {source org})
        props      (:props event)
        decoded    (json/decode (json/encode props :key-fn json/write-camel-key)
                                :key-fn json/read-kebab-key)]
    (t/is (= exemptions (:sso-exemptions props)))
    (t/is (= [{:organization-id (str org)}] (:sso-exemptions decoded)))
    (t/is (= (str org) (get-in decoded [:move-audit-scope :source :organization-id])))
    (t/is (= #{:source-team-id :dest-team-id :sso-exemptions :move-audit-scope}
             (set (keys props))))
    (t/is (= "rpc-v1" (get-in event [:context :sso-audit-provenance])))
    (t/is (= "rpc-v1" (get-in event [:context :move-audit-provenance])))))

(t/deftest ordinary-rpc-exemption-provenance-is-server-owned
  (let [org        (uuid/next)
        request    (reify yetti.request/IRequest
                     (get-header [_ _] nil)
                     (remote-addr [_] "127.0.0.1"))
        params     (with-meta {::rpc/profile-id profile-id
                               ::rpc/request-at (ct/now)
                               :sso-audit-provenance "forged"
                               :sso-exemptions "forged"}
                     {:app.http/request request})
        event      (audit/prepare-rpc-event {::rpc/module "main"}
                                            {::sv/name "create-file"}
                                            params {} [{:organization-id org}])
        no-exemptions (audit/prepare-rpc-event {::rpc/module "main"}
                                               {::sv/name "create-file"}
                                               params
                                               (with-meta {} {::audit/context {:sso-audit-provenance "forged"
                                                                               "ssoAuditProvenance" "forged"}}))]
    (t/is (= "rpc-v1" (get-in event [:context :sso-audit-provenance])))
    (t/is (= [{:organization-id org}] (get-in event [:props :sso-exemptions])))
    (t/is (nil? (get-in no-exemptions [:context :sso-audit-provenance])))
    (t/is (not (contains? (:context no-exemptions) "ssoAuditProvenance")))
    (t/is (not (contains? (:props no-exemptions) :sso-exemptions)))))

(t/deftest webhook-transit-removes-private-prop-variants
  (let [submitted (atom nil)
        event     {:name "move-files"
                   :props {:sso-exemptions "private"
                           :move-audit-scope "private"
                           :ssoExemptions "forged"
                           'ssoExemptions "forged"
                           'sso-exemptions "forged"
                           "sso-exemptions" "forged"
                           "ssoExemptions" "forged"
                           :moveAuditScope "forged"
                           'moveAuditScope "forged"
                           'move-audit-scope "forged"
                           "move-audit-scope" "forged"
                           "moveAuditScope" "forged"
                           :kept "visible"}
                   ::webhooks/event? true}]
    (with-redefs [cf/flags #{}
                  cf/audit-persist? false
                  cf/telemetry-enabled? false
                  cf/webhooks-enabled? true
                  jobs/submit (fn [_ params] (reset! submitted params))]
      (#'audit/process-event {} event))
    (let [payload (transit/decode-str (get-in @submitted [::jobs/params :event-blob]))]
      (t/is (= {:kept "visible"} (:props payload))))))
